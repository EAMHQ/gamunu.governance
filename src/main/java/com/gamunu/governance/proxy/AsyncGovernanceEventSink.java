// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEvent;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Wraps the synchronous audit sink with a bounded virtual-thread queue so
 * persistence I/O does not run on the request thread.
 */
@Primary
@Component
public class AsyncGovernanceEventSink implements GovernanceEventSink {

    private static final Logger log = LoggerFactory.getLogger(AsyncGovernanceEventSink.class);
    private static final int MAX_QUEUE_CAPACITY = 50_000;
    private static final int MAX_BATCH_SIZE = 100;
    private static final int MAX_PERSIST_ATTEMPTS = 3;

    private record AuditWorkItem(GovernanceEvent event, CompletableFuture<Void> persisted) {}

    private final BlockingQueue<AuditWorkItem> queue = new LinkedBlockingQueue<>(MAX_QUEUE_CAPACITY);
    private final GovernanceEventSink delegate;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final LongAdder droppedEvents = new LongAdder();
    private final long enqueueTimeoutMs;
    private final long appendTimeoutMs;
    private final long shutdownTimeoutMs;
    private volatile Thread workerThread;

    public AsyncGovernanceEventSink(
            @Qualifier("durableAuditSink") GovernanceEventSink delegate,
            @Value("${gamunu.audit.enqueue-timeout-ms:2000}") long enqueueTimeoutMs,
            @Value("${gamunu.audit.append-timeout-ms:10000}") long appendTimeoutMs,
            @Value("${gamunu.audit.shutdown-timeout-ms:30000}") long shutdownTimeoutMs
    ) {
        this.delegate = delegate;
        this.enqueueTimeoutMs = enqueueTimeoutMs;
        this.appendTimeoutMs = appendTimeoutMs;
        this.shutdownTimeoutMs = shutdownTimeoutMs;
    }

    @PostConstruct
    void startWorker() {
        workerThread = Thread.ofVirtual().name("gamunu-audit-worker").start(() -> {
            while (running.get() || !queue.isEmpty()) {
                try {
                    AuditWorkItem item = queue.poll(250, TimeUnit.MILLISECONDS);
                    if (item != null) {
                        List<AuditWorkItem> batch = new ArrayList<>(MAX_BATCH_SIZE);
                        batch.add(item);
                        queue.drainTo(batch, MAX_BATCH_SIZE - 1);
                        persistBatch(batch);
                    }
                } catch (InterruptedException e) {
                    if (running.get()) {
                        Thread.currentThread().interrupt();
                        failQueuedEvents(e);
                        break;
                    }
                }
            }
        });
    }

    @Override
    public void recordCompletion(GovernanceContext context, int upstreamStatus, long latencyMs, String outcome) {
        enqueueAndAwait(new GovernanceEvent(context, upstreamStatus, latencyMs, outcome));
    }

    @Override
    public void recordCompletions(List<GovernanceEvent> events) {
        events.forEach(this::enqueueAndAwait);
    }

    private void enqueueAndAwait(GovernanceEvent event) {
        CompletableFuture<Void> persisted = new CompletableFuture<>();
        boolean queued;
        try {
            queued = running.get() && queue.offer(
                    new AuditWorkItem(event, persisted), enqueueTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AuditPersistenceException("Interrupted while waiting to queue the audit event", ex);
        }
        if (!queued) {
            droppedEvents.increment();
            throw new AuditPersistenceException(
                    "Audit queue did not accept event within " + enqueueTimeoutMs + " ms");
        }
        try {
            persisted.get(appendTimeoutMs, TimeUnit.MILLISECONDS);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new AuditPersistenceException("Interrupted while waiting for durable audit append", ex);
        } catch (TimeoutException ex) {
            throw new AuditPersistenceException(
                    "Audit append was not confirmed within " + appendTimeoutMs + " ms", ex);
        } catch (ExecutionException ex) {
            throw new AuditPersistenceException("Durable audit append failed", ex.getCause());
        }
    }

    @PreDestroy
    void drainOnShutdown() {
        running.set(false);
        Thread worker = workerThread;
        if (worker == null) {
            return;
        }
        try {
            worker.join(shutdownTimeoutMs);
            if (worker.isAlive()) {
                log.error("Audit worker did not drain {} queued events within {} ms",
                        queue.size(), shutdownTimeoutMs);
                failQueuedEvents(new IllegalStateException("Audit worker shutdown deadline exceeded"));
            }
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            failQueuedEvents(ex);
            log.error("Interrupted while waiting for audit worker shutdown", ex);
        }
    }

    public long getDroppedCount() {
        return droppedEvents.sum();
    }

    private void persistBatch(List<AuditWorkItem> batch) {
        RuntimeException failure = null;
        for (int attempt = 1; attempt <= MAX_PERSIST_ATTEMPTS; attempt++) {
            try {
                delegate.recordCompletions(batch.stream().map(AuditWorkItem::event).toList());
                batch.forEach(item -> item.persisted().complete(null));
                return;
            } catch (RuntimeException ex) {
                failure = ex;
                if (attempt < MAX_PERSIST_ATTEMPTS) {
                    try {
                        Thread.sleep(100L * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        failure.addSuppressed(interrupted);
                        break;
                    }
                }
            }
        }
        droppedEvents.add(batch.size());
        log.error("Failed to persist audit batch after {} attempts; rejected {} waiting request(s)",
                MAX_PERSIST_ATTEMPTS, batch.size(), failure);
        RuntimeException finalFailure = failure != null
                ? failure
                : new IllegalStateException("Audit batch persistence failed");
        batch.forEach(item -> item.persisted().completeExceptionally(finalFailure));
    }

    private void failQueuedEvents(Exception cause) {
        AuditPersistenceException failure =
                new AuditPersistenceException("Audit worker stopped before append completed", cause);
        AuditWorkItem item;
        while ((item = queue.poll()) != null) {
            item.persisted().completeExceptionally(failure);
        }
    }

    public static final class AuditPersistenceException extends RuntimeException {
        public AuditPersistenceException(String message) {
            super(message);
        }

        public AuditPersistenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}