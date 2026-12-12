package com.pi.runtime.llm;

import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;

import java.util.Locale;

/**
 * Exponential backoff retry policy for transient LLM API errors (429 / 5xx / timeout / connection reset).
 * Mirrors Pi's retryAssistantCall behavior while honoring CancelToken during backoff sleeps.
 */
public record RetryPolicy(int maxAttempts, long initialBackoffMs, long maxBackoffMs) {

    public RetryPolicy {
        if (maxAttempts < 1) {
            throw new IllegalArgumentException("maxAttempts must be >= 1");
        }
        if (initialBackoffMs < 0 || maxBackoffMs < 0) {
            throw new IllegalArgumentException("backoff must be >= 0");
        }
    }

    public static RetryPolicy defaults() {
        return new RetryPolicy(3, 500, 8000);
    }

    public static RetryPolicy noRetry() {
        return new RetryPolicy(1, 0, 0);
    }

    public boolean isRetryable(AgentMessage response) {
        if (response == null || response.getStopReason() != AgentMessage.StopReason.ERROR) {
            return false;
        }
        String err = response.getErrorMessage();
        if (err == null || err.isBlank()) {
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

    public long backoffMsForAttempt(int attemptNumber) {
        if (initialBackoffMs == 0) {
            return 0;
        }
        long shift = Math.min(attemptNumber - 1, 10);
        long delay = initialBackoffMs * (1L << shift);
        return Math.min(delay, maxBackoffMs);
    }

    /**
     * Sleeps for the specified delay in small chunks so CancelToken interrupts backoff promptly.
     *
     * @return false if cancelled during sleep, true otherwise.
     */
    public boolean sleepInterruptibly(long delayMs, CancelToken cancelToken) {
        if (delayMs <= 0) {
            return cancelToken == null || !cancelToken.isCancelled();
        }
        long deadline = System.currentTimeMillis() + delayMs;
        while (System.currentTimeMillis() < deadline) {
            if (cancelToken != null && cancelToken.isCancelled()) {
                return false;
            }
            long remaining = deadline - System.currentTimeMillis();
            try {
                Thread.sleep(Math.min(remaining, 50));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return cancelToken == null || !cancelToken.isCancelled();
    }
}
