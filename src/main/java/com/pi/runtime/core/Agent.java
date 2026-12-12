package com.pi.runtime.core;

import com.pi.runtime.llm.LlmClient;
import com.pi.runtime.model.AgentEvent;
import com.pi.runtime.model.AgentMessage;
import com.pi.runtime.model.CancelToken;
import com.pi.runtime.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Stateful Agent facade mirroring packages/agent/src/agent.ts.
 * Manages conversation messages, steering/follow-up queues, Abort/CancelToken, and event subscribers.
 */
public class Agent {
    private final AgentLoop loop;
    private volatile String model;
    private final String systemPrompt;
    private final int maxSteps;
    private final int maxTokensPerCall;

    private final List<AgentMessage> messages = new ArrayList<>();
    private final Queue<AgentMessage> steeringQueue = new ConcurrentLinkedQueue<>();
    private final Queue<AgentMessage> followUpQueue = new ConcurrentLinkedQueue<>();
    private final List<Consumer<AgentEvent>> listeners = new CopyOnWriteArrayList<>();

    private final AtomicBoolean running = new AtomicBoolean(false);
    private volatile CancelToken activeCancelToken;

    public Agent(LlmClient llmClient, ToolRegistry toolRegistry, String model, String systemPrompt) {
        this(llmClient, toolRegistry, model, systemPrompt, 20, 4096);
    }

    public Agent(
            LlmClient llmClient,
            ToolRegistry toolRegistry,
            String model,
            String systemPrompt,
            int maxSteps,
            int maxTokensPerCall
    ) {
        this.loop = new AgentLoop(llmClient, toolRegistry);
        this.model = model;
        this.systemPrompt = systemPrompt;
        this.maxSteps = maxSteps;
        this.maxTokensPerCall = maxTokensPerCall;
    }

    public Runnable subscribe(Consumer<AgentEvent> listener) {
        listeners.add(listener);
        return () -> listeners.remove(listener);
    }

    public List<AgentMessage> prompt(String userText) {
        return prompt(List.of(AgentMessage.user(userText)));
    }

    public List<AgentMessage> prompt(List<AgentMessage> inputMessages) {
        if (!running.compareAndSet(false, true)) {
            throw new IllegalStateException(
                    "Agent is already processing a prompt. Use steer() or followUp() to queue messages, or abort().");
        }
        CancelToken token = new CancelToken();
        this.activeCancelToken = token;
        try {
            AgentLoop.Config config = new AgentLoop.Config(
                    model,
                    systemPrompt,
                    maxSteps,
                    maxTokensPerCall,
                    3,
                    () -> drainQueue(steeringQueue),
                    () -> drainQueue(followUpQueue)
            );
            return loop.run(messages, inputMessages, config, token, this::emit);
        } finally {
            this.activeCancelToken = null;
            running.set(false);
        }
    }

    /** Mid-run steering message: injected immediately before the next inner-loop LLM call. */
    public void steer(String text) {
        steeringQueue.add(AgentMessage.user(text));
    }

    /** Queued follow-up message: executed by outer loop only after current turn finishes. */
    public void followUp(String text) {
        followUpQueue.add(AgentMessage.user(text));
    }

    /** Cooperative cancellation of the active run (aborts HTTP stream + running subprocesses). */
    public void abort() {
        CancelToken token = this.activeCancelToken;
        if (token != null) {
            token.cancel();
        }
    }

    public String getModel() {
        return model;
    }

    public void setModel(String newModel) {
        if (newModel == null || newModel.isBlank()) {
            throw new IllegalArgumentException("Model must not be blank");
        }
        this.model = newModel.trim();
    }

    public boolean isRunning() {
        return running.get();
    }

    public List<AgentMessage> getMessages() {
        return List.copyOf(messages);
    }

    public void replaceMessages(List<AgentMessage> newMessages) {
        if (running.get()) {
            throw new IllegalStateException("Cannot replace messages while agent is running");
        }
        messages.clear();
        messages.addAll(newMessages);
    }

    public void emit(AgentEvent event) {
        for (Consumer<AgentEvent> listener : listeners) {
            try {
                listener.accept(event);
            } catch (Exception ignored) {
            }
        }
    }

    private List<AgentMessage> drainQueue(Queue<AgentMessage> queue) {
        List<AgentMessage> drained = new ArrayList<>();
        AgentMessage m;
        while ((m = queue.poll()) != null) {
            drained.add(m);
        }
        return drained;
    }
}
