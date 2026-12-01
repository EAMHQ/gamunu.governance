// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.proxy;

import com.gamunu.governance.proxy.AsyncGovernanceEventSink.AuditPersistenceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

import java.util.Map;

@RestControllerAdvice
public class AuditPersistenceExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(AuditPersistenceExceptionHandler.class);

    @ExceptionHandler(AuditPersistenceException.class)
    public ResponseEntity<Map<String, String>> handleAuditUnavailable(AuditPersistenceException exception) {
        log.error("Request could not be completed because durable audit persistence is unavailable", exception);
        return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                .header(HttpHeaders.RETRY_AFTER, "1")
                .body(Map.of(
                        "error", "audit_unavailable",
                        "message", "The governance audit service is temporarily unavailable. Retry the request."));
    }
}
