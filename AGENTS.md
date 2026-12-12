# pi-java-runtime 项目开发规范

本文件定义 `pi-java-runtime` 项目的工程开发约定，所有新增功能、重构与文档整理均须遵循。

## 1. Java 语法风格（以 JDK 1.8 习惯为主）

- 业务代码与测试代码尽量使用 **JDK 1.8 经典语法**，降低阅读门槛，方便单步 Debug 学习源码：
  - 使用标准不可变类 / POJO + `getXxx()`，不使用 `record`；
  - 使用经典 `switch / case / break / default`，不使用 `switch ->` 表达式；
  - 使用传统 `if (obj instanceof String)` 强转，不使用 `instanceof` 模式匹配；
  - 使用字符串拼接，不使用 `"""` 文本块；
  - 使用 `Collections.singletonList` / `Collections.singletonMap` / `Arrays.asList` / `new LinkedHashMap<>()`，不使用 `List.of` / `Map.of`；
  - 使用 `Paths.get`、`Files.readAllBytes` / `Files.write`、`str == null || str.trim().isEmpty()`，不使用 `Path.of`、`Files.readString`、`String.isBlank()`。
- 仅在零第三方依赖的底层基础设施处（如原生 `java.net.http.HttpClient`、子进程树 `Process.descendants()`）允许保留必要的高版本标准库调用。

## 2. 阿里巴巴 Java 开发规范

- **线程池规范**：禁止使用 `Executors.newSingleThreadExecutor()` / `newFixedThreadPool()` 等快捷方法，统一手动创建有界队列 `ThreadPoolExecutor`，显式指定线程名 `ThreadFactory` 与拒绝策略。
- **代码块与分支**：所有 `if` / `else` / `for` / `while` 必须带 `{}` 大括号，禁止单行省略；`switch` 必须包含 `default` 分支。
- **常量与命名**：严禁魔法值，常量统一抽取为 `private static final` 全大写下划线命名；布尔类型成员变量不加 `is` 前缀（如 `error`，对应 getter 仍为 `isError()`）。
- **集合与异常**：集合初始化尽量指定合理容量；禁止空 `catch` 静默吞异常（预期可忽略的异常必须写明中文注释原因）。

## 3. JSON 工具选型

- 全项目统一使用 **阿里巴巴 Fastjson2**（`com.alibaba.fastjson2:fastjson2`），通过 `JSON.toJSONString`、`JSON.parseObject`、`JSONObject`、`JSONArray` 完成序列化与 SSE 流式解析。
- 禁止重新引入 Jackson、Gson 等其他 JSON 库，保持极简依赖。

## 4. 注释规范（源码学习友好）

- 所有类必须有类级中文 Javadoc，说明定位、设计要点及与原版 Pi（`repos/pi`）的对应模块。
- 所有 `public` / `protected` 方法必须有规范中文 Javadoc（含 `@param`、`@return`）。
- 核心算法与协议差异处（如双层主循环、切点避开 `TOOL_RESULT`、`Split Turn`、Anthropic/Gemini 协议差异、取消与重试逻辑）必须配有清晰的行内中文注释。

## 5. 文档命名与目录规范

- 项目文档统一放在 `docs/` 目录下，文件名默认使用**中文命名**（如 `能力清单与Pi原版逻辑对齐说明.md`）。
- 仅在约定俗成、使用英文更自然准确的专有名词或技术惯例场景保留英文（如 `README.md`、`AGENTS.md`、`SKILL.md`、`Pi`、`Agent`）。

## 6. 核心逻辑对齐与验证

- 任何重构或风格调整不得破坏与原版 Pi 对齐的核心机制（双层主循环、`LENGTH` 截断保护、安全切点与 `Split Turn` 压缩、树形 JSONL 会话与分支、多厂商协议路由与重试）。
- 每次改动提交前必须运行 `mvn test`，确保全量单元测试通过，且不得将 `.env` 等敏感文件提交至 Git。
