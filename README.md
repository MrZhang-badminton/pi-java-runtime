# pi-java-runtime

用 Java 21 实现的教学版 Agent Runtime。项目借鉴 Pi 的主循环和会话设计，用 JDK HttpClient 处理流式请求，用 Fastjson2 解析 JSON，用 JUnit 5 验证运行行为。

## 本地运行

在包含 [pom.xml](pom.xml) 的项目根目录执行。测试和演示都无需模型密钥，首次构建可能需要下载 Maven 依赖。

```bash
mvn test
mvn compile exec:java -Dexec.args="--demo"
```

演示会先让 `read_file` 缺少参数，再补齐路径读取 `pom.xml`，最后打印压缩后的会话树。它使用预设的模型响应和内存会话。

## 文档

| 目标 | 阅读入口 |
|---|---|
| 启动演示、配置模型或查询交互命令 | [00、快速开始与学习路线](docs/00、快速开始与学习路线.md) |
| 跟踪一次请求，理解模型、工具和会话如何协作 | [01、项目架构与源码导读](docs/01、项目架构与源码导读.md) |
| 在 IDEA 用两个断点看完三轮模型调用 | [02、Agent运行时Debug指南](docs/02、Agent运行时Debug指南.md) |
| 对照 Pi 的 TypeScript 源码，分清移植逻辑和 Java 版扩展 | [03、Java版与Pi原版能力对照](docs/03、Java版与Pi原版能力对照.md) |

已有 Java 基础的读者可以直接从 [02 的天气查询](docs/02、Agent运行时Debug指南.md#1先用两个断点跑通天气查询)开始。接入真实模型前请先阅读 [00 的工作区说明](docs/00、快速开始与学习路线.md#3按需接入真实模型)，内置工具可以写文件和执行本机命令。
