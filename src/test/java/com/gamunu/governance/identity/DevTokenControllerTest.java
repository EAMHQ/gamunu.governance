// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.identity;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;

import static org.junit.jupiter.api.Assertions.assertEquals;

class DevTokenControllerTest {

    @Test
    void tokenIsSignedWithProcessLocalKeyAndPreservesClaimsAsJson() throws Exception {
        GuidedSetupSigningKey signingKey = new GuidedSetupSigningKey();
        DevTokenController controller = new DevTokenController(signingKey, new ObjectMapper());

        var response = controller.mintLocalDevJwt(new DevTokenController.MintTokenRequest(
                "developer@example.com",
                "tenant-a",
                "ENGINEERING",
                "CONFIDENTIAL",
                "BROWSER"));

        assertEquals(200, response.getStatusCode().value());
        var jwt = NimbusJwtDecoder.withSecretKey(signingKey.key())
                .macAlgorithm(MacAlgorithm.HS256)
                .build()
                .decode(response.getBody().get("access_token"));
        assertEquals("tenant-a", jwt.getClaimAsString("gamunu_tenant"));
        assertEquals("developer@example.com", jwt.getClaimAsString("email"));
    }

    @Test
    void rejectsBlankEmail() throws Exception {
        DevTokenController controller = new DevTokenController(
                new GuidedSetupSigningKey(), new ObjectMapper());

        var response = controller.mintLocalDevJwt(
                new DevTokenController.MintTokenRequest(" ", null, null, null, null));

        assertEquals(400, response.getStatusCode().value());
    }
}
