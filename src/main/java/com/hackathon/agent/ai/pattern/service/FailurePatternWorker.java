package com.hackathon.agent.ai.pattern.service;

import com.hackathon.agent.ai.pattern.FailurePatternProperties;
import com.hackathon.agent.ai.pattern.service.FailurePatternStore.Claim;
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
 * Runs the analyses users started, one after the other on a thread of its own, so the API never waits for the
 * model. It only picks up analyses queued through the API; it never starts one by itself.
 */
@Component
@ConditionalOnBooleanProperty(name = "agent.patterns.enabled")
public class FailurePatternWorker implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(FailurePatternWorker.class);

    private final FailurePatternStore store;
    private final FailurePatternRunner runner;
    private final FailurePatternProperties properties;
    private ScheduledExecutorService executor;

    public FailurePatternWorker(FailurePatternStore store, FailurePatternRunner runner, FailurePatternProperties properties) {
        this.store = store;
        this.runner = runner;
        this.properties = properties;
    }

    @Override
    public synchronized void start() {
        if (executor != null) {
            return;
        }
        executor = Executors.newSingleThreadScheduledExecutor(Thread.ofPlatform().name("failure-pattern-analysis").daemon().factory());
        executor.scheduleWithFixedDelay(this::processPending, properties.pollIntervalMs(), properties.pollIntervalMs(),
                TimeUnit.MILLISECONDS);
        log.info("Failure pattern analysis enabled: maxTaskRuns={} maxGroups={}", properties.maxTaskRuns(), properties.maxGroups());
    }

    /** Processes every analysis users queued; also called directly by tests. */
    public void processPending() {
        try {
            Optional<Claim> claim;
            while (!Thread.currentThread().isInterrupted() && (claim = store.claimNext()).isPresent()) {
                runner.run(claim.get());
            }
        } catch (RuntimeException e) {
            log.error("Failure pattern analysis cycle failed", e);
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
                log.warn("Failure pattern analysis did not stop in time; its lease will expire");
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
