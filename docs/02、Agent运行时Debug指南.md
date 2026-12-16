# 02、Agent运行时Debug指南

## 摘要

先跟完天气查询的 3 轮模型调用，弄清工具结果如何改变下一轮输入。
全程用本地测试，不需要 API Key，也不验证真实模型的判断力。
每次放行前，先预测下一次会停在哪里，再核对消息和变量。
第一次调试直接从[第 1 节](#1先用两个断点跑通天气查询)开始。

> 适用于本项目 Java 21 版。下文的行号对应 2026-12-17 的源码。若编辑器只打开文件，按方法名和断点所在语句定位。整体架构见[01、项目架构与源码导读](01、项目架构与源码导读.md)。

## 目录

- [1、先用两个断点跑通天气查询](#1先用两个断点跑通天气查询)　用 5 次停顿看清错误回填和最终退出。
- [2、看双层循环如何接收消息和停止](#2看双层循环如何接收消息和停止)　区分插话、排队、取消、截断和熔断。
- [3、验证压缩如何保留工具调用对](#3验证压缩如何保留工具调用对)　手算切点，再跟一次超长轮次压缩。
- [4、跟踪会话落盘和溢出续跑](#4跟踪会话落盘和溢出续跑)　区分磁盘历史、当前分支和下一次模型输入。
- [5、用离线流式响应和变更实验自测](#5用离线流式响应和变更实验自测)　跟踪参数分片，再用小实验验证理解。

---

## 1、先用两个断点跑通天气查询

**第一遍只看模型调用前和工具结果回填前。** 同一个问题会请求模型 3 次，产生 2 条工具结果，天气工具的业务方法只执行 1 次。先想想这三个数字为什么不同。

**准备环境。** 在 IntelliJ IDEA 中用项目根目录的 [pom.xml](../pom.xml) 导入 Maven 项目，将 Project SDK 和测试运行时设为 JDK 21。也可以先在包含该文件的目录里验证测试能运行。

```bash
mvn -version
mvn -Dtest='AgentLoopTest#testToolSelfCorrectionAndMultiTurnLoop' test
```

首次构建可能需要 Maven 下载依赖。命令行看到 `Tests run: 1` 和 `BUILD SUCCESS` 即可。依赖已缓存时可加 `-o`。上述命令只验证测试，下面用 IDEA 的 **Debug** 启动同一个方法。

**开始单步调试。**

1. 在 [AgentLoop.java:319](../src/main/java/com/pi/runtime/core/AgentLoop.java#L319) 的 `streamAssistantResponse(...)` 调用行设置断点 A。在 [AgentLoop.java:386](../src/main/java/com/pi/runtime/core/AgentLoop.java#L386) 的 `contextMessages.add(result)` 设置断点 B。
2. 打开 [AgentLoopTest.java:25](../src/test/java/com/pi/runtime/AgentLoopTest.java#L25)，点击 `testToolSelfCorrectionAndMultiTurnLoop` 左侧运行图标，选择 Debug 该方法。先禁用其他断点。
3. 在 Debug 窗口的 Watches 加入 `steps`、`contextMessages.size()`、`newMessages.size()`。停在 B 时再展开局部变量 `result`。每次点 **Resume Program** 到下一处断点。
4. 断点在当前语句执行前停下。要观察添加后的列表，点一次 **Step Over**。如果变量显示不可用，确认当前栈帧是 `AgentLoop.executeLoop`，且该变量已赋值。

**对照这 5 次停顿。** 下表记录的是当前行执行前的值，索引从 0 开始。

| 顺序 | 断点 | `steps` | `contextMessages.size()` | 看什么 |
|---|---|---:|---:|---|
| 1 | A | 1 | 1 | 唯一消息为用户的“今天天气怎么样” |
| 2 | B | 1 | 2 | `tc-1` 缺少 `city`，`result.isError()` 为 `true` |
| 3 | A | 2 | 3 | 第 3 条消息是上一步的错误，含 `Missing required field 'city'` |
| 4 | B | 2 | 4 | `tc-2` 传入 `Shanghai`，结果为 `Shanghai: Sunny 22C`，错误标志为 `false` |
| 5 | A | 3 | 5 | 最新消息是成功的工具结果，最终回答还没生成 |

此时在[测试的第 88 行](../src/test/java/com/pi/runtime/AgentLoopTest.java#L88)加一个断点再放行。展开 `produced`，核对这 6 条消息的顺序。逐个对照请求的 `ToolCall.id` 与结果的 `toolCallId`。

```text
USER         今天天气怎么样
ASSISTANT    tc-1  get_weather({})
TOOL_RESULT  tc-1  缺少 city
ASSISTANT    tc-2  get_weather({"city":"Shanghai"})
TOOL_RESULT  tc-2  Shanghai: Sunny 22C
ASSISTANT    Shanghai is Sunny 22C.
```

**从事件核对执行次数。** 在同一个测试断点展开 `eventTypes`。可以数到 3 个 `TURN_START`、2 个 `TOOL_EXECUTION_END` 和 6 个 `MESSAGE_END`。第一条工具请求虽然未通过校验，依然有工具结束事件。要确认业务方法是否执行，请看下一步。

**第二遍只追一个问题，谁补上了上海？** 在 [ToolRegistry.java:96](../src/main/java/com/pi/runtime/tool/ToolRegistry.java#L96) 跟过 `validate`，第一次直接返回错误，只有第二次会到 [107 行](../src/main/java/com/pi/runtime/tool/ToolRegistry.java#L107) 的 `tool.execute`。再看 [Mock 的第二次响应](../src/test/java/com/pi/runtime/AgentLoopTest.java#L65)，测试先断言错误已传回，再主动填入上海。这个用例验证了错误传递，真实模型也可能选择追问城市。

**分清三份消息。** 想看真正传入模型客户端的内容，在 [AgentLoop.java:434](../src/main/java/com/pi/runtime/core/AgentLoop.java#L434) 展开 `req.getMessages()`。此处已执行上下文变换，系统提示词单独放在 `req.getSystemPrompt()` 中。

| 变量 | 用途 | 什么时候看到差异 |
|---|---|---|
| `contextMessages` | 当前循环持有的上下文 | 可能带入历史，压缩时可被原地更新 |
| `newMessages` | 本次循环新增的消息 | 续跑时从空列表开始，已有历史不重复返回 |
| `req.getMessages()` | 本次发给客户端的消息列表副本 | 启用上下文变换后，可能只保留裁剪后的内容 |

## 2、看双层循环如何接收消息和停止

**内层决定要不要再问一次模型，外层决定要不要开始下一项排队任务。** 先禁用上一节断点，单独 Debug [testSteeringAndFollowUpDualLoop](../src/test/java/com/pi/runtime/AgentLoopTest.java#L95)。Mock 在第一次模型调用期间同时提交两条消息。

| 断点 | 放行前的预测 | 单步后核对 |
|---|---|---|
| [AgentLoop.java:395](../src/main/java/com/pi/runtime/core/AgentLoop.java#L395) | 工具结果已经写入，哪条消息先出队？ | 第一次执行后 `pendingMessages` 只有 `STEER_NOW` |
| [AgentLoop.java:307](../src/main/java/com/pi/runtime/core/AgentLoop.java#L307) | 第二次请求会看到什么？ | 在 `steps == 1` 时停下，执行注入后列表尾部是 `STEER_NOW` |
| [AgentLoop.java:399](../src/main/java/com/pi/runtime/core/AgentLoop.java#L399) | 内层何时退出？ | 第二次模型返回 `inner done`，没有新工具或插话，才取出 `FOLLOWUP_LATER` |
| [AgentLoop.java:434](../src/main/java/com/pi/runtime/core/AgentLoop.java#L434) | 第三次请求里还有插话吗？ | `req.getMessages()` 同时包含之前的插话和这次跟进，最终回复为 `all done` |

在 307 行右键设置条件 `steps == 1` 可跳过首次进入。这里只在调用模型前递增 `steps`，所以 307 行的值比本轮 319 行小 1。**不要在 Watches 里调用 `config.getPollSteering().get()` 或 `config.getPollFollowUp().get()`**，它们会[排空队列](../src/main/java/com/pi/runtime/core/Agent.java#L367)，改变调试结果。

**用不同的退出路径做对照。** 当前 Java 版在 [350 行](../src/main/java/com/pi/runtime/core/AgentLoop.java#L350) 串行遍历整批工具，轮末才读取 Steering。当前工具结束后，同批剩余工具仍可能执行。需要取消时看 `CancelToken`。

| 调试入口 | 建议断点和变量 | 预期行为 |
|---|---|---|
| [testAbortCancellationStopsLoop](../src/test/java/com/pi/runtime/AgentLoopTest.java#L160) | [AgentLoop:324](../src/main/java/com/pi/runtime/core/AgentLoop.java#L324) 的 `assistantMsg.getStopReason()` | Mock 主动调用 `abort()` 并返回 `ABORTED`。本轮结束，跳过工具和排队逻辑 |
| [testDuplicateToolCallLoopGuard](../src/test/java/com/pi/runtime/AgentLoopTest.java#L175) | [AgentLoop:363](../src/main/java/com/pi/runtime/core/AgentLoop.java#L363) 的 `sig`、`count`、`toolCallCounts` | 相同参数的 `ping` 前两次返回 `pong`，第三次被拦截，第四次请求模型才得到总结 |
| [天气用例](../src/test/java/com/pi/runtime/AgentLoopTest.java#L25)的步数实验 | [AgentLoop:285](../src/main/java/com/pi/runtime/core/AgentLoop.java#L285) 的 `steps`、`config.getMaxSteps()` | 达到上限时生成停止消息并返回，不再请求模型。默认上限为 20，复现方法见[第 5 节](#5用离线流式响应和变更实验自测) |

**重复调用计数按一次 `executeLoop` 累积。** [签名生成](../src/main/java/com/pi/runtime/core/AgentLoop.java#L444)使用工具名和顶层按键排序的参数，调用 ID 不参与。即使中间换过工具，旧计数也不会清零。重复拦截会把错误交还模型，步数耗尽则结束运行。

**输出截断和模型报错走两条路径。** [337 行](../src/main/java/com/pi/runtime/core/AgentLoop.java#L337) 只在存在工具调用且停止原因为 `LENGTH` 时进入，整批跳过执行，每个调用各收到一条错误结果。`ERROR` 和 `ABORTED` 更早就返回了。第 4 节会跟踪其中一种可恢复的 `ERROR`。

## 3、验证压缩如何保留工具调用对

**切点表示第一条要保留的原文。** 两个测试的切点都是下标 3，但下标 3 对应的消息不同。把断点放在 [ContextCompactor.java:401](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L401) 和 [424 行](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L424)，分别调试下面两个方法。

**先手算 4 条消息的切点。** 打开 [testCutPointNeverSplitsToolCallAndToolResult](../src/test/java/com/pi/runtime/ContextCompactorTest.java#L26)。预算是 50 个 Token，先写下你预计要保留的第一条消息。

```text
下标   角色与内容                           能否作为保留起点
 0     USER                                 可以
 1     ASSISTANT   read_file(tc1)           可以
 2     TOOL_RESULT tc1 的大段文件内容         不可以
 3     ASSISTANT   final answer 1           可以
```

- 401 行看 `i`、`accumulated` 和 `valid`。从 3 倒推到 2 时达到预算，合法下标只有 `[0, 1, 3]`。
- 算法从 2 向后找第一个合法位置，选中 3。调用和结果一起进入待摘要部分，保留的原文只有最终回答。
- 424 行确认 `cutIndex == 3`、`turnStart == 0`。切点位于同一个用户轮次内部，所以 `isSplitTurn()` 为真。

**再跟一个轮次内的两次工具调用。** Debug [testSplitTurnDualSummaryAndDeterministicFileOps](../src/test/java/com/pi/runtime/ContextCompactorTest.java#L48)。这一次预算为 40，原文有 6 条。在 [prepareCompaction 第 499 行](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L499) 展开下表中的变量。

| 变量 | 本例内容 |
|---|---|
| `toSummarize` | 空列表，没有更早轮次 |
| `turnPrefix` | 下标 0～2，用户请求、读文件调用及其结果 |
| `retainedTail` | 下标 3～5，写文件调用、对应结果和最终回答 |
| `readFiles` | 包含 `src/A.java`，路径取自待摘要部分的工具调用参数 |

在 [compact 第 531 行](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L531) 继续。历史为空时使用 `No prior history.`，本例只调用一次轮次前缀摘要，最终文本含 `Turn Context (split turn)` 和文件路径。路径清单记录了调用涉及的文件，判断写操作成功还要检查工具结果。

**把触发阈值和保留预算分开看。** [shouldCompact](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L324) 比较估算用量和有效窗口，超过才触发。[findCutPoint](../src/main/java/com/pi/runtime/compaction/ContextCompactor.java#L391) 用 `keepRecentTokens` 选保留起点。想看 Token 怎么估算，可在[混合估算测试](../src/test/java/com/pi/runtime/ContextCompactorTest.java#L97)核对最近一次有效用量 1200 加后续消息估算 2，合计 1202。

## 4、跟踪会话落盘和溢出续跑

**先用树形会话测试看历史，再用 AgentSession 测试看事件如何变成历史。** 只运行第 1 节的 `Agent` 测试不会进入 `AgentSession` 的落盘监听器。

**练习 A · 同一份 JSONL 为什么有 4 条记录，当前分支只有 3 条？**

1. Debug [testJsonlPersistenceReloadAndBranching](../src/test/java/com/pi/runtime/TreeSessionManagerTest.java#L19)。在 [TreeSessionManager.java:124](../src/main/java/com/pi/runtime/session/TreeSessionManager.java#L124) 观察 `activeLeafId`，单步后它指向 `reply 1`，此时还没有追加新记录。
2. 在[测试第 35 行](../src/test/java/com/pi/runtime/TreeSessionManagerTest.java#L35)暂停，复制 `file` 的路径打开临时 JSONL。比较 `turn 2a` 和 `turn 2b` 的 `parentId`，两者都等于 `e2.getId()`。JUnit 可能在测试结束时清理临时目录。
3. 跟进 [getActivePath](../src/main/java/com/pi/runtime/session/TreeSessionManager.java#L143)，从当前叶子逆向查父节点，再反转。重开文件后默认用[最后读到的记录](../src/main/java/com/pi/runtime/session/TreeSessionManager.java#L55)作为叶子。本例最后写入了 `turn 2b`，仅切换叶子而没有追加记录时，重开不会记住这次切换。

```text
turn 1 → reply 1 ┬→ turn 2a
                 └→ turn 2b  ← 当前叶子
```

再跑 [testCompactionEntryRebuildsContextWithRetainedTail](../src/test/java/com/pi/runtime/TreeSessionManagerTest.java#L47)，跟到 [buildContextMessages 第 177 行](../src/main/java/com/pi/runtime/session/TreeSessionManager.java#L177)。当前 Java 实现把 `retainedTail` 存在压缩节点内，重建结果依次为 `COMPACTION_SUMMARY`、`recent tail`、`new turn`。这个用例使用内存存储，没有文件。恢复消息历史也不能证明崩溃前外部操作是否成功。

**练习 B · 在发请求之前主动压缩。** Debug [midTurnTransformTriggersAutoCompactAndReinjectsActiveFileSnapshot](../src/test/java/com/pi/runtime/core/AgentSessionTest.java#L76)。这个测试使用临时文件和真实的本地工具，模型和摘要回复由 Mock 提供。

| 断点 | 观察目标 |
|---|---|
| [AgentSession:124](../src/main/java/com/pi/runtime/core/AgentSession.java#L124) | `MESSAGE_END` 触发消息追加。临时的上下文溢出错误会被上一行过滤 |
| [AgentSession:152](../src/main/java/com/pi/runtime/core/AgentSession.java#L152) | 检查 `estimatedTokens`。窗口 1000，预留 100，缓冲 100，有效阈值为 800。第三次正常请求前超过阈值 |
| [AgentSession:285](../src/main/java/com/pi/runtime/core/AgentSession.java#L285) | `finalSummary` 已拼入文件快照。执行后追加压缩节点，再用 `rebuilt` 更新循环持有的列表 |
| [测试第 115 行](../src/test/java/com/pi/runtime/core/AgentSessionTest.java#L115) | 第三次正常请求首条为摘要，含 `IMPORTANT_SNAPSHOT_LINE=42`。最后核对 3 次正常请求和 1 次摘要请求 |

**练习 C · 在模型拒绝请求后压缩续跑。** Debug [testContextOverflowAutoCompactionAndContinueRun](../src/test/java/com/pi/runtime/AgentLoopTest.java#L226)。这里用回调模拟压缩，重点是验证原始提问只出现一次。

1. [Agent.java:227](../src/main/java/com/pi/runtime/core/Agent.java#L227) 检查 `last`，第一次请求返回 `context_length_exceeded`。跨过 232 行，确认内存末尾的错误回复被移除。
2. [测试第 256 行](../src/test/java/com/pi/runtime/AgentLoopTest.java#L256) 查看 `compacted`，它已有摘要和原问题。回调返回成功后，[Agent.java:240](../src/main/java/com/pi/runtime/core/Agent.java#L240) 调用 `continueRun()`。
3. [AgentLoop.java:242](../src/main/java/com/pi/runtime/core/AgentLoop.java#L242) 查看 `contextMessages.size() == 2` 和 `newMessages.isEmpty()`。续跑复用已有上下文。回到[测试第 239 行](../src/test/java/com/pi/runtime/AgentLoopTest.java#L239)，确认请求只含摘要和一条 `fix the bug`。最终模型共调用 2 次，压缩回调调用 1 次。

**对照两条路径。** 练习 B 在同一次 `executeLoop` 内变换上下文。练习 C 的第一次循环已结束，续跑会重新初始化 `steps` 和 `toolCallCounts`。跨次恢复由外层的 `maxRecoveryRetries` 另行限制。

## 5、用离线流式响应和变更实验自测

**先跟一次真实解析器处理预设的 SSE 数据。** Debug [anthropicAdapterParsesStreamingTextToolUseAndCacheUsage](../src/test/java/com/pi/runtime/llm/MultiProviderLlmTest.java#L93)。它从内存读取分片，无需网络，也不会执行读文件工具。

1. 在 [AnthropicMessagesAdapter.java:390](../src/main/java/com/pi/runtime/llm/AnthropicMessagesAdapter.java#L390) 看两次 `partial`，每次 Step Over 后检查 `acc.argumentsJson`。
2. 在 [416 行](../src/main/java/com/pi/runtime/llm/AnthropicMessagesAdapter.java#L416) 检查拼好的 `{"path":"pom.xml"}`。两段参数按同一个分片索引归入一次工具调用。
3. 在[测试第 124 行](../src/test/java/com/pi/runtime/llm/MultiProviderLlmTest.java#L124) 展开 `msg`。正文是 `Let me check.`，停止原因是 `TOOL_USE`，唯一调用为 `toolu_123` 对应的 `read_file`。回想第 1 节，主循环拿到这样的消息后才会调度工具。

**再跟一次请求重试，区分模型步数和请求次数。** 打开[路由重试测试](../src/test/java/com/pi/runtime/llm/MultiProviderLlmTest.java#L166)，在 [MultiProviderLlmClient:182](../src/main/java/com/pi/runtime/llm/MultiProviderLlmClient.java#L182) 查看 `spec.getProtocol()` 和 `attempt`，再 Step Over 查看本次的 `lastResponse`。前两次模拟 429，第三次成功。换成 Google 适配器后，模拟的 400 只尝试一次。测试把退避起点缩短至 5 毫秒，CLI 默认是 500 毫秒。这里直接调用路由器，`AgentLoop` 的断点不会命中。

**可选实验只改测试副本。** 在同一测试类里复制天气测试方法并改名，保留 `@Test`。每次从原始用例重新复制，按表中预期调整副本断言。实验结束后移除自己新增的副本，运行 `mvn test` 复查。

| 先预测 | 在副本中改什么 | 应观察到什么 |
|---|---|---|
| 只允许两步，还能生成最终回答吗？ | 把[构造器](../src/test/java/com/pi/runtime/AgentLoopTest.java#L83)换成 `new Agent(mockLlm, tools, "mock", "sys", 2, 4096)` | 模型调用 2 次，成功的工具结果已写回，末条消息包含 `Reached maxSteps` |
| 参数完整但输出被截断，还会执行工具吗？ | 仅把[第二次响应](../src/test/java/com/pi/runtime/AgentLoopTest.java#L73)的 `TOOL_USE` 改为 `LENGTH`。在第三次 Mock 返回前断言末条消息的 `isError()` | `tc-2` 得到含 `truncated` 的错误，[工具执行行](../src/main/java/com/pi/runtime/tool/ToolRegistry.java#L107)一次也不会命中。Mock 最终仍会输出预设天气，不能靠最后一句判断执行成功 |

**调试结束后关掉源码，试着画出一次请求。** 能回答下面三个问题，就可以开始手写最小循环了。

- 一次用户输入为什么对应三次模型调用、两条工具结果和一次工具业务方法执行？
- 一轮里有两个串行工具，第一个执行时收到插话，第二个还会执行吗？换成取消信号会怎样？
- 哪些消息保存在 JSONL，哪些会出现在下一次请求中？溢出续跑为什么没有重复添加用户问题？

完成后到 [03、Java版与Pi原版能力对照](03、Java版与Pi原版能力对照.md)核对队列、并发和压缩记录的差异，或返回[学习路线](00、快速开始与学习路线.md)。
