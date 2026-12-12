package com.pi.runtime.model;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 线程安全的协作式取消令牌（对应 JavaScript 的 AbortController / AbortSignal）。
 *
 * 【学习重点】
 * 支持外部注册取消回调（如关闭阻塞中的 HTTP SSE 输入流、强杀 run_bash 子进程树），
 * 且保证幂等性：cancel() 只触发一次，若注册回调时已经处于取消状态则立刻同步执行回调。
 *
 * @author pi-java-runtime
 */
public class CancelToken {
    private final AtomicBoolean cancelled = new AtomicBoolean(false);
    private final List<Runnable> listeners = new CopyOnWriteArrayList<Runnable>();

    /**
     * 判断当前令牌是否已被取消。
     *
     * @return true 表示已取消
     */
    public boolean isCancelled() {
        return cancelled.get();
    }

    /**
     * 触发取消信号，并依次唤醒所有已注册的清理回调（幂等，多次调用仅首次生效）。
     */
    public void cancel() {
        if (cancelled.compareAndSet(false, true)) {
            for (Runnable listener : listeners) {
                runSafely(listener);
            }
        }
    }

    /**
     * 注册取消回调；如果注册时令牌已经取消，则立即执行该回调，避免竞态漏触发。
     *
     * @param listener 取消时要执行的清理动作
     */
    public void onCancel(Runnable listener) {
        if (listener == null) {
            return;
        }
        if (cancelled.get()) {
            runSafely(listener);
        } else {
            listeners.add(listener);
        }
    }

    /** 隔离单个监听器的异常，避免某一个清理动作抛错阻断后续资源释放。 */
    private static void runSafely(Runnable listener) {
        try {
            listener.run();
        } catch (Exception ignored) {
            // 取消清理回调允许幂等失败（例如流或子进程已被提前关闭）
        }
    }
}
