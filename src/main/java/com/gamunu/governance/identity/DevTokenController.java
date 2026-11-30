package com.gamunu.governance.identity;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.*;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/dev")
@ConditionalOnProperty(name = "gamunu.setup.guided-mode", havingValue = "true")
public class DevTokenController {

    public record MintTokenRequest(
            String email,
            String tenantId,
            String department,
            String clearance,
            String clientSurface
    ) {}

    @PostMapping("/token")
    public Map<String, String> mintLocalDevJwt(@RequestBody MintTokenRequest req) throws Exception {
        long now = Instant.now().getEpochSecond();
        String headerJson = "{\"alg\":\"HS256\",\"typ\":\"JWT\"}";
        String payloadJson = """
                {"sub":"dev-%s","email":"%s","gamunu_tenant":"%s","department":"%s","clearance":"%s","client_surface":"%s","iat":%d,"exp":%d}
                """.formatted(
                req.email(),
                req.email(),
                req.tenantId() != null ? req.tenantId() : "default-tenant",
                req.department() != null ? req.department() : "ENGINEERING",
                req.clearance() != null ? req.clearance() : "CONFIDENTIAL",
                req.clientSurface() != null ? req.clientSurface() : "BROWSER",
                now,
                now + 3600
        ).trim();

        String encodedHeader = base64Url(headerJson.getBytes(StandardCharsets.UTF_8));
        String encodedPayload = base64Url(payloadJson.getBytes(StandardCharsets.UTF_8));
        String signingInput = encodedHeader + "." + encodedPayload;

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(SecurityConfig.LOCAL_DEV_HMAC_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String signature = base64Url(mac.doFinal(signingInput.getBytes(StandardCharsets.UTF_8)));

        return Map.of(
                "access_token", signingInput + "." + signature,
                "token_type", "Bearer",
                "note", "Local Guided-Setup JWT. Disabled automatically when gamunu.setup.guided-mode=false."
        );
    }

    private String base64Url(byte[] bytes) {
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }
}