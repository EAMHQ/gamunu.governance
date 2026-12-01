// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy;

import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceContext;
import com.gamunu.governance.proxy.spi.GovernanceContracts.GovernanceEventSink;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;

class AsyncGovernanceEventSinkTest {

    @Test
    void acknowledgesOnlyAfterDelegatePersistsBatch() {
        GovernanceEventSink delegate = mock(GovernanceEventSink.class);
        AsyncGovernanceEventSink sink = new AsyncGovernanceEventSink(delegate, 100, 1_000, 1_000);
        sink.startWorker();

        try {
            sink.recordCompletion(context(), 200, 15, "SUCCESS");
        } finally {
            sink.drainOnShutdown();
        }

        verify(delegate, timeout(100).times(1)).recordCompletions(anyList());
    }

    @Test
    void reportsFailureAfterDurableAppendRetriesAreExhausted() {
        GovernanceEventSink delegate = mock(GovernanceEventSink.class);
        doThrow(new IllegalStateException("database unavailable"))
                .when(delegate).recordCompletions(anyList());
        AsyncGovernanceEventSink sink = new AsyncGovernanceEventSink(delegate, 100, 1_000, 1_000);
        sink.startWorker();

        try {
            assertThrows(AsyncGovernanceEventSink.AuditPersistenceException.class,
                    () -> sink.recordCompletion(context(), 200, 15, "SUCCESS"));
        } finally {
            sink.drainOnShutdown();
        }

        verify(delegate, timeout(100).times(3)).recordCompletions(anyList());
    }

    private GovernanceContext context() {
        return new GovernanceContext("trace-a", "tenant-a", "subject-a", "test-model", false,
                new HashMap<>());
    }
}
