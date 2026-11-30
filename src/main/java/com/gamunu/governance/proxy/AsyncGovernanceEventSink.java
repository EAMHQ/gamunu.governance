package com.gamunu.governance.proxy;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Primary;
import org.springframework.stereotype.Component;

import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.LongAdder;

/**
 * Decorator Pattern: Wraps the synchronous audit sink with a bounded Virtual-Thread queue
 * so disk/database/SIEM I/O adds 0 ms to user chatbot latency.
 */
@Primary
@Component
public class AsyncGovernanceEventSink implements GovernanceEventSink {

    private static final Logger log = LoggerFactory.getLogger(AsyncGovernanceEventSink.class);
    private static final int MAX_QUEUE_CAPACITY = 50_000;

    private record AuditWorkItem(GovernanceContext ctx, int status, long latencyMs, String outcome) {}

    private final BlockingQueue<AuditWorkItem> queue = new LinkedBlockingQueue<>(MAX_QUEUE_CAPACITY);
    private final GovernanceEventSink delegate;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final LongAdder droppedEvents = new LongAdder();

    public AsyncGovernanceEventSink(@Qualifier("durableAuditSink") GovernanceEventSink delegate) {
        this.delegate = delegate;
    }


    @PostConstruct
    void startWorker() {
        Thread.ofVirtual().name("gamunu-audit-worker").start(() -> {
            while (running.get() || !queue.isEmpty()) {
                try {
                    AuditWorkItem item = queue.poll(250, TimeUnit.MILLISECONDS);
                    if (item != null) {
                        delegate.recordCompletion(item.ctx(), item.status(), item.latencyMs(), item.outcome());
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                } catch (Exception ex) {
                    log.error("Failed to persist audit event: {}", ex.getMessage());
                }
            }
        });
    }

    @Override
    public void recordCompletion(GovernanceContext context, int upstreamStatus, long latencyMs, String outcome) {
        if (!queue.offer(new AuditWorkItem(context, upstreamStatus, latencyMs, outcome))) {
            droppedEvents.increment();
            log.warn("Audit queue saturated ({} capacity). Dropped event traceId={} (totalDropped={})",
                    MAX_QUEUE_CAPACITY, context.traceId(), droppedEvents.sum());
        }
    }

    @PreDestroy
    void drainOnShutdown() {
        running.set(false);
    }

    public long getDroppedCount() {
        return droppedEvents.sum();
    }
}