// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/dev")
@Profile("dev")
@ConditionalOnProperty(name = "gamunu.setup.guided-mode", havingValue = "true")
public class DevTokenController {

    private final GuidedSetupSigningKey signingKey;
    private final ObjectMapper objectMapper;

    public DevTokenController(GuidedSetupSigningKey signingKey, ObjectMapper objectMapper) {
        this.signingKey = signingKey;
        this.objectMapper = objectMapper;
    }

    public record MintTokenRequest(
            String email,
            String tenantId,
            String department,
            String clearance,
            String clientSurface
    ) {}

    @PostMapping("/token")
    public ResponseEntity<Map<String, String>> mintLocalDevJwt(@RequestBody MintTokenRequest req) throws Exception {
        if (req == null || req.email() == null || req.email().isBlank()) {
            return ResponseEntity.badRequest().body(Map.of("error", "A non-blank email is required."));
        }
        long now = Instant.now().getEpochSecond();
        String headerJson = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
        Map<String, Object> claims = new LinkedHashMap<>();
        claims.put("sub", "dev-" + req.email().trim());
        claims.put("email", req.email().trim());
        claims.put("gamunu_tenant", defaultIfBlank(req.tenantId(), "default-tenant"));
        claims.put("department", defaultIfBlank(req.department(), "ENGINEERING"));
        claims.put("clearance", defaultIfBlank(req.clearance(), "CONFIDENTIAL"));
        claims.put("client_surface", defaultIfBlank(req.clientSurface(), "BROWSER"));
        claims.put("iat", now);
        claims.put("exp", now + 3600);

        String encodedHeader = base64Url(headerJson.getBytes(StandardCharsets.UTF_8));
        String encodedPayload = base64Url(objectMapper.writeValueAsBytes(claims));
        String signingInput = encodedHeader + "." + encodedPayload;

        javax.crypto.Mac mac = javax.crypto.Mac.getInstance("HmacSHA256");
        mac.init(signingKey.key());
        String signature = base64Url(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));

        return ResponseEntity.ok(Map.of(
                "access_token", signingInput + "." + signature,
                "token_type", "Bearer",
                "note", "Local development JWT. Available only with the dev profile and guided mode enabled."
        ));
    }

    private String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }

    private String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}