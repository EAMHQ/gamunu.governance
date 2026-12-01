// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import java.time.Instant;
import java.util.Map;

public interface AuditCheckpointAnchor {

    record SignedCheckpoint(
            String tenantId,
            long sequence,
            Instant occurredAt,
            String entryHash,
            String keyId,
            String signature
    ) {}

    void store(SignedCheckpoint checkpoint);

    Map<Long, SignedCheckpoint> readForTenant(String tenantId);

    boolean isConfigured();
}
