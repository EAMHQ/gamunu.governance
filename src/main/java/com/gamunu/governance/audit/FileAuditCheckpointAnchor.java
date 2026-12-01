// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.audit;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.channels.FileChannel;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.stream.Stream;

@Component
public class FileAuditCheckpointAnchor implements AuditCheckpointAnchor {

    private static final String FORMAT_VERSION = "GAMUNU-CHECKPOINT-1";
    private final Path directory;

    public FileAuditCheckpointAnchor(
            @Value("${gamunu.audit.checkpoint-directory:}") String directory
    ) {
        this.directory = directory == null || directory.isBlank()
                ? null
                : Path.of(directory).toAbsolutePath().normalize();
    }

    @Override
    public void store(SignedCheckpoint checkpoint) {
        requireConfigured();
        try {
            Files.createDirectories(directory);
            Path file = checkpointPath(checkpoint.tenantId(), checkpoint.sequence());
            byte[] content = encode(checkpoint);
            try {
                try (FileChannel channel = FileChannel.open(
                        file, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
                    ByteBuffer buffer = ByteBuffer.wrap(content);
                    while (buffer.hasRemaining()) {
                        channel.write(buffer);
                    }
                    channel.force(true);
                }
            } catch (FileAlreadyExistsException alreadyStored) {
                if (!java.util.Arrays.equals(Files.readAllBytes(file), content)) {
                    throw new IllegalStateException("Conflicting checkpoint already exists for this tenant and sequence");
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Could not write audit checkpoint anchor", ex);
        }
    }

    @Override
    public Map<Long, SignedCheckpoint> readForTenant(String tenantId) {
        requireConfigured();
        if (!Files.isDirectory(directory)) {
            return Map.of();
        }

        String prefix = tenantDirectoryPrefix(tenantId);
        Map<Long, SignedCheckpoint> checkpoints = new LinkedHashMap<>();
        try (Stream<Path> files = Files.list(directory)) {
            for (Path file : files.filter(path -> path.getFileName().toString().startsWith(prefix)
                    && path.getFileName().toString().endsWith(".checkpoint")).toList()) {
                SignedCheckpoint checkpoint = decode(Files.readAllBytes(file));
                if (!tenantId.equals(checkpoint.tenantId())) {
                    throw new IllegalStateException("Checkpoint tenant does not match its filename");
                }
                if (!file.getFileName().toString().equals(
                        tenantDirectoryPrefix(tenantId) + checkpoint.sequence() + ".checkpoint")) {
                    throw new IllegalStateException("Checkpoint sequence does not match its filename");
                }
                if (checkpoints.put(checkpoint.sequence(), checkpoint) != null) {
                    throw new IllegalStateException("Duplicate external checkpoint sequence");
                }
            }
        } catch (IOException ex) {
            throw new IllegalStateException("Could not read audit checkpoint anchors", ex);
        }
        return Map.copyOf(checkpoints);
    }

    @Override
    public boolean isConfigured() {
        return directory != null;
    }

    private void requireConfigured() {
        if (directory == null) {
            throw new IllegalStateException(
                    "Configure GAMUNU_AUDIT_CHECKPOINT_DIRECTORY on storage independent from PostgreSQL");
        }
    }

    private Path checkpointPath(String tenantId, long sequence) {
        return directory.resolve(tenantDirectoryPrefix(tenantId) + sequence + ".checkpoint");
    }

    private String tenantDirectoryPrefix(String tenantId) {
        return CryptoUtils.sha256Hex(tenantId) + "-";
    }

    private byte[] encode(SignedCheckpoint checkpoint) {
        String contents = String.join("\n",
                FORMAT_VERSION,
                encodeText(checkpoint.tenantId()),
                Long.toString(checkpoint.sequence()),
                checkpoint.occurredAt().toString(),
                checkpoint.entryHash(),
                encodeText(checkpoint.keyId()),
                checkpoint.signature(),
                "");
        return contents.getBytes(StandardCharsets.UTF_8);
    }

    private SignedCheckpoint decode(byte[] contents) {
        String[] fields = new String(contents, StandardCharsets.UTF_8).split("\n", -1);
        if (fields.length != 8 || !FORMAT_VERSION.equals(fields[0]) || !fields[7].isEmpty()) {
            throw new IllegalStateException("Malformed audit checkpoint anchor");
        }
        try {
            return new SignedCheckpoint(
                    decodeText(fields[1]),
                    Long.parseLong(fields[2]),
                    Instant.parse(fields[3]),
                    fields[4],
                    decodeText(fields[5]),
                    fields[6]
            );
        } catch (RuntimeException ex) {
            throw new IllegalStateException("Malformed audit checkpoint fields", ex);
        }
    }

    private String encodeText(String value) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString(value.getBytes(StandardCharsets.UTF_8));
    }

    private String decodeText(String value) {
        return new String(Base64.getUrlDecoder().decode(value), StandardCharsets.UTF_8);
    }
}
