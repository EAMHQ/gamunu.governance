// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.mcp;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class McpToolSchemaValidatorTest {

    private final McpToolSchemaValidator validator =
            new McpToolSchemaValidator(new ObjectMapper());

    @Test
    void acceptsArgumentsMatchingRequiredTypesAndRanges() {
        String schema = """
                {
                  "type": "object",
                  "properties": {
                    "customer_id": {"type": "string", "minLength": 1},
                    "amount": {"type": "number", "minimum": 0.01}
                  },
                  "required": ["customer_id", "amount"],
                  "additionalProperties": false
                }
                """;

        assertNull(validator.validate(schema, "{\"customer_id\":\"C-17\",\"amount\":12.5}"));
    }

    @Test
    void rejectsMissingFieldsWrongTypesAndAdditionalProperties() {
        String schema = """
                {
                  "type": "object",
                  "properties": {"amount": {"type": "number", "minimum": 1}},
                  "required": ["amount"],
                  "additionalProperties": false
                }
                """;

        assertNotNull(validator.validate(schema, "{}"));
        assertNotNull(validator.validate(schema, "{\"amount\":\"large\"}"));
        assertNotNull(validator.validate(schema, "{\"amount\":5,\"admin\":true}"));
    }

    @Test
    void deniesToolsWithoutAnApprovedSchema() {
        assertNotNull(validator.validate(null, "{}"));
    }
}
