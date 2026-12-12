package com.pi.runtime.cli;

import com.pi.runtime.core.AgentSession;
import com.pi.runtime.llm.ModelSpec;

import java.util.Scanner;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * 终端交互命令循环壳层（对应 Pi 原版 modes/interactive/ 的命令分发层）。
 *
 * 使用显式有界单线程工作池异步执行 {@link AgentSession#prompt(String)}，
 * 从而解放主线程在 Agent 运行期间持续响应 /abort、/steer、/followup 等控制命令。
 *
 * @author pi-java-runtime
 */
public class InteractiveShell {

    private static final String CMD_STEER_PREFIX = "/steer ";
    private static final String CMD_FOLLOWUP_PREFIX = "/followup ";
    private static final String CMD_BRANCH_PREFIX = "/branch ";
    private static final String CMD_MODEL_PREFIX = "/model ";
    private static final int WORKER_QUEUE_CAPACITY = 16;

    private final AgentSession session;
    private final ConsoleRenderer renderer;

    /**
     * 构造交互命令行壳层。
     *
     * @param session  会话编排层
     * @param renderer 控制台渲染器
     */
    public InteractiveShell(AgentSession session, ConsoleRenderer renderer) {
        this.session = session;
        this.renderer = renderer;
    }

    /**
     * 启动交互式 REPL 循环，直到用户输入 /exit、/quit 或输入流结束。
     */
    public void run() {
        // 遵循阿里巴巴 Java 开发规范：手动创建有界队列 ThreadPoolExecutor，禁止使用 Executors 快捷方法
        ExecutorService worker = createAgentWorkerExecutor();

        try (Scanner scanner = new Scanner(System.in)) {
            while (true) {
                if (!session.isRunning()) {
                    System.out.print("\npi> ");
                }
                if (!scanner.hasNextLine()) {
                    break;
                }
                final String line = scanner.nextLine().trim();
                if (line.isEmpty()) {
                    continue;
                }

                if ("/exit".equals(line) || "/quit".equals(line)) {
                    session.abort();
                    break;
                }
                if (handleSlashCommand(line)) {
                    continue;
                }

                if (session.isRunning()) {
                    System.out.println("[busy] Agent 正在运行。请使用 /steer <消息> 插话、/followup <消息> 排队、或 /abort 打断。");
                    continue;
                }

                worker.submit(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            session.prompt(line);
                        } catch (Exception e) {
                            System.err.println("\n[error] " + e.getMessage());
                        } finally {
                            System.out.print("\npi> ");
                        }
                    }
                });
            }
        } finally {
            worker.shutdownNow();
        }
    }

    /**
     * 分发内置斜杠命令。
     *
     * @param line 用户输入整行
     * @return true 表示已作为命令处理，false 表示普通对话输入
     */
    private boolean handleSlashCommand(String line) {
        if ("/abort".equals(line)) {
            session.abort();
            System.out.println("\n[cancel] 已发送取消信号。");
            return true;
        }
        if (line.startsWith(CMD_STEER_PREFIX)) {
            String msg = line.substring(CMD_STEER_PREFIX.length()).trim();
            session.steer(msg);
            System.out.println("[steer] 已注入中途纠偏消息: " + msg);
            return true;
        }
        if (line.startsWith(CMD_FOLLOWUP_PREFIX)) {
            String msg = line.substring(CMD_FOLLOWUP_PREFIX.length()).trim();
            session.followUp(msg);
            System.out.println("[followup] 已加入排队续跑消息: " + msg);
            return true;
        }
        if ("/tree".equals(line)) {
            renderer.printTree(session);
            return true;
        }
        if (line.startsWith(CMD_BRANCH_PREFIX)) {
            if (session.isRunning()) {
                System.out.println("[branch] 请先等待当前任务完成或 /abort。");
                return true;
            }
            String targetId = line.substring(CMD_BRANCH_PREFIX.length()).trim();
            try {
                int count = session.branchFrom(targetId);
                System.out.println("[branch] 已切换至历史节点 " + targetId + "，当前上下文消息数=" + count);
            } catch (Exception e) {
                System.out.println("[branch] 切换失败: " + e.getMessage());
            }
            return true;
        }
        if ("/models".equals(line)) {
            renderer.printModels(session.getModelRegistry(), session.getCurrentModel());
            return true;
        }
        if (line.startsWith(CMD_MODEL_PREFIX)) {
            if (session.isRunning()) {
                System.out.println("[model] 请先等待当前任务完成或 /abort。");
                return true;
            }
            String targetRef = line.substring(CMD_MODEL_PREFIX.length()).trim();
            try {
                ModelSpec next = session.switchModel(targetRef);
                System.out.println("[model] 已切换模型为 " + next.qualifiedId()
                        + " [" + next.getProtocol() + "] (baseUrl=" + next.getBaseUrl()
                        + ", contextWindow=" + next.getContextWindow() + ")");
            } catch (Exception e) {
                System.out.println("[model] 切换失败: " + e.getMessage());
            }
            return true;
        }
        if ("/compact".equals(line)) {
            if (session.isRunning()) {
                System.out.println("[compact] 请先等待当前任务完成。");
                return true;
            }
            boolean compacted = session.compact();
            if (!compacted) {
                System.out.println("[compact] 当前无可压缩内容。");
            }
            return true;
        }
        return false;
    }

    /** 创建显式命名、有界队列的单工作线程池（符合阿里巴巴开发规范）。 */
    private static ExecutorService createAgentWorkerExecutor() {
        return new ThreadPoolExecutor(
                1,
                1,
                0L,
                TimeUnit.MILLISECONDS,
                new LinkedBlockingQueue<Runnable>(WORKER_QUEUE_CAPACITY),
                new ThreadFactory() {
                    @Override
                    public Thread newThread(Runnable r) {
                        Thread t = new Thread(r, "pi-agent-worker");
                        t.setDaemon(true);
                        return t;
                    }
                },
                new ThreadPoolExecutor.AbortPolicy()
        );
    }
}
