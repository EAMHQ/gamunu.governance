// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.gamunu.governance.proxy.model.ChatCompletionEnvelope;
import org.junit.jupiter.api.Assertions;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

@SpringBootTest(properties = "gamunu.upstream.default-api-key=test-provider-key")
@ActiveProfiles("dev")
class GamunuGovernanceApplicationTests {

    @Autowired
    private ObjectMapper objectMapper;

    @Test
    void contextLoads() {
    }

    @Test
    void chatCompletionEnvelopePreservesMessages() throws Exception {
        ChatCompletionEnvelope envelope = objectMapper.readValue("""
                {
                  "model": "gpt-4o-mini",
                  "messages": [{"role": "user", "content": "ping"}],
                  "stream": false,
                  "temperature": 0.2
                }
                """, ChatCompletionEnvelope.class);

        Assertions.assertEquals("gpt-4o-mini", envelope.getModel());
        Assertions.assertEquals("ping",
                ((java.util.Map<?, ?>) envelope.getMessages().getFirst()).get("content"));

        var payload = envelope.toUnifiedMap();
        Assertions.assertTrue(payload.containsKey("messages"));
        Assertions.assertFalse(payload.containsKey("message"));
        Assertions.assertEquals(0.2, payload.get("temperature"));

        var serialized = objectMapper.readTree(
                objectMapper.writeValueAsString(envelope)
        );
        Assertions.assertFalse(serialized.has("extraFields"));
        Assertions.assertTrue(serialized.has("temperature"));
        Assertions.assertEquals(0.2, serialized.get("temperature").doubleValue());
    }
}
