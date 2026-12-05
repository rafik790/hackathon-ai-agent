package com.hackathon.agent.ai.reliability.service;

import com.hackathon.agent.ai.reliability.ReliabilityAgentProperties;
import com.hackathon.agent.ai.reliability.service.ReliabilityAgentStore.Claim;
import java.util.Optional;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * Answers the questions users asked, one after the other on a thread of its own, so the API never waits for the
 * model. It only picks up questions queued through the API; it never starts anything by itself.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.reliability.enabled")
public class ReliabilityAgentWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(ReliabilityAgentWorker.class);

    private final ReliabilityAgentStore store;
    private final ReliabilityAgentRunner runner;
    private final ReliabilityAgentProperties properties;
    private ScheduledExecutorService executor;

    public ReliabilityAgentWorker(ReliabilityAgentStore store, ReliabilityAgentRunner runner, ReliabilityAgentProperties properties) {
        this.store = store;
        this.runner = runner;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("reliability-agent").daemon().factory());
        executor.scheduleWithFixedDelay(this::processPending, properties.pollIntervalMs(), properties.pollIntervalMs(),
                TimeUnit.MILLISECONDS);
        log.info("Interactive reliability agent enabled: maxIterations={} maxToolCalls={} timeoutSeconds={}", properties.maxIterations(),
                properties.maxToolCalls(), properties.timeoutSeconds());
    }

    /** Answers every queued question; also called directly by tests. */
    public void processPending() {
        try {
            Optional<Claim> claim;
            while (!Thread.currentThread().isInterrupted() && (claim = store.claimNext()).isPresent()) {
                runner.run(claim.get());
            }
        } catch (RuntimeException e) {
            log.error("Reliability agent cycle failed", e);
        }
    }

    @Override
    public synchronized void stop() {
        if (executor == null) {
            return;
        }
        executor.shutdownNow();
        try {
            if (!executor.awaitTermination(10, TimeUnit.SECONDS)) {
                log.warn("Reliability agent did not stop in time; its lease will expire");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        executor = null;
    }

    @Override
    public synchronized boolean isRunning() {
        return executor != null;
    }
}
