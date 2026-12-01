// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.time.Instant;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class FileAuditCheckpointAnchorTest {

    @TempDir
    Path directory;

    @Test
    void storesCheckpointCreateOnlyAndReadsItBack() {
        FileAuditCheckpointAnchor anchor = new FileAuditCheckpointAnchor(directory.toString());
        AuditCheckpointAnchor.SignedCheckpoint checkpoint =
                new AuditCheckpointAnchor.SignedCheckpoint(
                        "tenant/a", 9L, Instant.parse("2026-12-01T00:00:00.123456Z"),
                        "entry-hash", "key-1", "signature");

        anchor.store(checkpoint);
        anchor.store(checkpoint);

        assertEquals(Map.of(9L, checkpoint), anchor.readForTenant("tenant/a"));
    }

    @Test
    void rejectsConflictingCheckpointForAnExistingSequence() {
        FileAuditCheckpointAnchor anchor = new FileAuditCheckpointAnchor(directory.toString());
        AuditCheckpointAnchor.SignedCheckpoint first =
                new AuditCheckpointAnchor.SignedCheckpoint(
                        "tenant-a", 3L, Instant.parse("2026-12-01T00:00:00Z"),
                        "hash-a", "key-1", "signature-a");
        AuditCheckpointAnchor.SignedCheckpoint conflicting =
                new AuditCheckpointAnchor.SignedCheckpoint(
                        "tenant-a", 3L, Instant.parse("2026-12-01T00:00:00Z"),
                        "hash-b", "key-1", "signature-b");
        anchor.store(first);

        assertThrows(IllegalStateException.class, () -> anchor.store(conflicting));
    }

    @Test
    void refusesToWriteWhenExternalStorageIsNotConfigured() {
        FileAuditCheckpointAnchor anchor = new FileAuditCheckpointAnchor("");

        assertThrows(IllegalStateException.class, () -> anchor.store(
                new AuditCheckpointAnchor.SignedCheckpoint(
                        "tenant-a", 1L, Instant.now(), "hash", "key", "sig")));
    }
}
