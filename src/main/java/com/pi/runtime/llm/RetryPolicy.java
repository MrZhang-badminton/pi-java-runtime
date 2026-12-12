package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.Locale;

/**
 * 大模型瞬时错误指数退避重试策略（对应 Pi 原版 retryAssistantCall 机制）。
 *
 * 【学习重点】
 * 1. 只重试瞬时故障（429 限流、5xx 服务端抖动、连接超时），对 400/401/403 确定性错误立即失败；
 * 2. 退避睡眠采用 50ms 切片轮询 CancelToken，保证用户在等待重试期间输入 /abort 能秒级中断。
 *
 * @author pi-java-runtime
 */
public final class RetryPolicy {

    /** 默认最大尝试次数（含首次请求） */
    private static final int DEFAULT_MAX_ATTEMPTS = 3;
    /** 默认首次退避毫秒数 */
    private static final long DEFAULT_INITIAL_BACKOFF_MS = 500L;
    /** 默认退避上限毫秒数 */
    private static final long DEFAULT_MAX_BACKOFF_MS = 8000L;
    /** 指数位移上限，防止 1L << shift 溢出 */
    private static final int MAX_BACKOFF_SHIFT = 10;
    /** 取消感知睡眠的轮询步长（毫秒） */
    private static final long CANCEL_POLL_INTERVAL_MS = 50L;

    private final int maxAttempts;
    private final long initialBackoffMs;
    private final long maxBackoffMs;

    /**
     * 构造重试策略。
     *
     * @param maxAttempts      最大尝试次数（必须 >= 1）
     * @param initialBackoffMs 首次重试退避时间（毫秒，>= 0）
     * @param maxBackoffMs     最大单次退避时间（毫秒，>= 0）
     */
    public RetryPolicy(int maxAttempts, long initialBackoffMs, long maxBackoffMs) {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (initialBackoffMs < 0 || maxBackoffMs < 0) {
            throw new IllegalArgumentException("backoff must be >= 0");
        }
        this.maxAttempts = maxAttempts;
        this.initialBackoffMs = initialBackoffMs;
        this.maxBackoffMs = maxBackoffMs;
    }

    /**
     * 创建默认重试策略：最多尝试 3 次，退避 500ms -> 1000ms，上限 8000ms。
     *
     * @return 默认重试策略
     */
    public static RetryPolicy defaults() {
        return new RetryPolicy(DEFAULT_MAX_ATTEMPTS, DEFAULT_INITIAL_BACKOFF_MS, DEFAULT_MAX_BACKOFF_MS);
    }

    /**
     * 创建不重试策略（仅执行 1 次）。
     *
     * @return 不重试策略
     */
    public static RetryPolicy noRetry() {
        return new RetryPolicy(1, 0L, 0L);
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public long getInitialBackoffMs() {
        return initialBackoffMs;
    }

    public long getMaxBackoffMs() {
        return maxBackoffMs;
    }

    /**
     * 判断本次模型错误是否属于可重试的瞬时故障。
     *
     * @param response 适配器返回的助手消息
     * @return true 表示值得重试，false 表示确定性错误或成功响应
     */
    public boolean isRetryable(AgentMessage response) {
        if (response == null || response.getStopReason() != AgentMessage.StopReason.ERROR) {
            return false;
        }
        String err = response.getErrorMessage();
        if (err == null || err.trim().isEmpty()) {
            return false;
        }
        String lower = err.toLowerCase(Locale.ROOT);
        return lower.contains("http 429")
                || lower.contains("http 500")
                || lower.contains("http 502")
                || lower.contains("http 503")
                || lower.contains("http 504")
                || lower.contains("http 529")
                || lower.contains("timed out")
                || lower.contains("timeout")
                || lower.contains("connection reset")
                || lower.contains("overloaded");
    }

    /**
     * 计算第 attemptNumber 次失败后的退避毫秒数（公式：initialBackoffMs * 2^(attempt-1)，不超过 maxBackoffMs）。
     *
     * @param attemptNumber 当前失败的尝试序号（从 1 开始）
     * @return 应等待的毫秒数
     */
    public long backoffMsForAttempt(int attemptNumber) {
        if (initialBackoffMs == 0L) {
            return 0L;
        }
        int shift = Math.min(Math.max(attemptNumber - 1, 0), MAX_BACKOFF_SHIFT);
        long delay = initialBackoffMs * (1L << shift);
        return Math.min(delay, maxBackoffMs);
    }

    /**
     * 可被 {@link CancelToken} 及时打断的退避等待。
     *
     * @param delayMs     计划等待毫秒数
     * @param cancelToken 协作式取消令牌
     * @return true 表示正常等完可继续重试，false 表示等待期间已被用户取消或线程中断
     */
    public boolean sleepInterruptibly(long delayMs, CancelToken cancelToken) {
        if (delayMs <= 0L) {
            return cancelToken == null || !cancelToken.isCancelled();
        }
        long deadline = System.currentTimeMillis() + delayMs;
        while (System.currentTimeMillis() < deadline) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                return false;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) {
                break;
            }
            try {
                // 按 50ms 小步长休眠，确保用户 /abort 时最多延迟 50ms 即可退出
                Thread.sleep(Math.min(remaining, CANCEL_POLL_INTERVAL_MS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return cancelToken == null || !cancelToken.isCancelled();
    }
}
