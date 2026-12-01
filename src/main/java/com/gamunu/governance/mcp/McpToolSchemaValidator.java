// SPDX-License-Identifier: Apache-2.0
package com.gamunu.governance.mcp;

import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Set;

@Component
public class McpToolSchemaValidator {

    private static final int MAX_ARGUMENT_BYTES = 64 * 1024;
    private static final int MAX_SCHEMA_BYTES = 64 * 1024;
    private static final int MAX_DEPTH = 32;
    private static final Set<String> SUPPORTED_SCHEMA_KEYWORDS = Set.of(
            "$schema", "$id", "title", "description", "type", "required", "properties",
            "additionalProperties", "enum", "items", "minLength", "maxLength", "pattern",
            "minimum", "maximum", "minItems", "maxItems", "minProperties", "maxProperties"
    );

    private final ObjectMapper objectMapper;

    public McpToolSchemaValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public String validate(String schemaJson, String argumentsJson) {
        if (schemaJson == null || schemaJson.isBlank()) {
            return "No approved JSON Schema is configured for this tool";
        }
        if (schemaJson.length() > MAX_SCHEMA_BYTES || argumentsJson == null
                || argumentsJson.length() > MAX_ARGUMENT_BYTES) {
            return "Tool schema or arguments exceed the allowed size";
        }

        try {
            JsonNode schema = objectMapper.readTree(schemaJson);
            JsonNode arguments = objectMapper.readTree(argumentsJson);
            if (schema == null || !schema.isObject()) {
                return "Configured tool schema must be a JSON object";
            }
            if (arguments == null || !arguments.isObject()) {
                return "Tool arguments must be a JSON object";
            }
            return validateNode(arguments, schema, "$", 0);
        } catch (Exception ex) {
            return "Tool schema or arguments contain invalid JSON";
        }
    }

    private String validateNode(JsonNode value, JsonNode schema, String path, int depth) {
        if (depth > MAX_DEPTH) {
            return path + " exceeds the maximum schema depth";
        }
        if (schema.isBoolean()) {
            return schema.asBoolean() ? null : path + " is not allowed by the schema";
        }
        if (!schema.isObject()) {
            return path + " has an invalid schema declaration";
        }
        for (String keyword : schema.propertyNames()) {
            if (!SUPPORTED_SCHEMA_KEYWORDS.contains(keyword)) {
                return path + " uses unsupported schema keyword '" + keyword + "'";
            }
        }

        JsonNode type = schema.get("type");
        if (type != null && !matchesType(value, type)) {
            return path + " must match the configured type";
        }
        JsonNode enumValues = schema.get("enum");
        if (enumValues != null) {
            if (!enumValues.isArray()) {
                return path + " has an invalid enum declaration";
            }
            boolean matched = false;
            for (JsonNode candidate : enumValues) {
                matched |= candidate.equals(value);
            }
            if (!matched) {
                return path + " is not an allowed value";
            }
        }

        if (value.isObject()) {
            JsonNode required = schema.get("required");
            if (required != null) {
                if (!required.isArray()) {
                    return path + " has an invalid required declaration";
                }
                for (JsonNode field : required) {
                    if (!field.isString() || !value.has(field.asString())) {
                        return path + " is missing a required property";
                    }
                }
            }
            JsonNode properties = schema.get("properties");
            if (properties != null && !properties.isObject()) {
                return path + " has an invalid properties declaration";
            }
            JsonNode additional = schema.get("additionalProperties");
            if (additional != null && !additional.isBoolean() && !additional.isObject()) {
                return path + " has an invalid additionalProperties declaration";
            }
            for (String name : value.propertyNames()) {
                JsonNode propertySchema = properties == null ? null : properties.get(name);
                if (propertySchema == null) {
                    if (additional != null && additional.isBoolean() && !additional.asBoolean()) {
                        return path + "." + name + " is not an allowed property";
                    }
                    if (additional != null && additional.isObject()) {
                        String error = validateNode(value.get(name), additional,
                                path + "." + name, depth + 1);
                        if (error != null) {
                            return error;
                        }
                    }
                } else {
                    String error = validateNode(value.get(name), propertySchema,
                            path + "." + name, depth + 1);
                    if (error != null) {
                        return error;
                    }
                }
            }
            if (exceeds(value.size(), schema, "minProperties", true)
                    || exceeds(value.size(), schema, "maxProperties", false)) {
                return path + " has an invalid number of properties";
            }
        } else if (value.isArray()) {
            if (exceeds(value.size(), schema, "minItems", true)
                    || exceeds(value.size(), schema, "maxItems", false)) {
                return path + " has an invalid number of items";
            }
            JsonNode itemSchema = schema.get("items");
            if (itemSchema != null) {
                if (!itemSchema.isObject()) {
                    return path + " has an invalid items declaration";
                }
                for (int index = 0; index < value.size(); index++) {
                    String error = validateNode(value.get(index), itemSchema,
                            path + "[" + index + "]", depth + 1);
                    if (error != null) {
                        return error;
                    }
                }
            }
        } else if (value.isString()) {
            int length = value.asString().length();
            if (exceeds(length, schema, "minLength", true)
                    || exceeds(length, schema, "maxLength", false)) {
                return path + " has an invalid string length";
            }
            JsonNode pattern = schema.get("pattern");
            if (pattern != null) {
                if (!pattern.isString() || pattern.asString().length() > 256) {
                    return path + " has an invalid pattern declaration";
                }
                try {
                    if (!java.util.regex.Pattern.compile(pattern.asString())
                            .matcher(value.asString()).find()) {
                        return path + " does not match the configured pattern";
                    }
                } catch (java.util.regex.PatternSyntaxException ex) {
                    return path + " has an invalid pattern declaration";
                }
            }
        } else if (value.isNumber()) {
            double number = value.asDouble();
            if (violatesNumericBound(number, schema, "minimum", true)
                    || violatesNumericBound(number, schema, "maximum", false)) {
                return path + " is outside the configured numeric range";
            }
        }
        return null;
    }

    private boolean matchesType(JsonNode value, JsonNode type) {
        if (type.isArray()) {
            for (JsonNode candidate : type) {
                if (matchesType(value, candidate)) {
                    return true;
                }
            }
            return false;
        }
        if (!type.isString()) {
            return false;
        }
        return switch (type.asString()) {
            case "object" -> value.isObject();
            case "array" -> value.isArray();
            case "string" -> value.isString();
            case "integer" -> value.isIntegralNumber();
            case "number" -> value.isNumber();
            case "boolean" -> value.isBoolean();
            case "null" -> value.isNull();
            default -> false;
        };
    }

    private boolean exceeds(int value, JsonNode schema, String keyword, boolean minimum) {
        JsonNode bound = schema.get(keyword);
        if (bound == null) {
            return false;
        }
        if (!bound.isIntegralNumber()) {
            return true;
        }
        return minimum ? value < bound.asInt() : value > bound.asInt();
    }

    private boolean violatesNumericBound(double value, JsonNode schema, String keyword, boolean minimum) {
        JsonNode bound = schema.get(keyword);
        if (bound == null) {
            return false;
        }
        if (!bound.isNumber()) {
            return true;
        }
        return minimum ? value < bound.asDouble() : value > bound.asDouble();
    }
}
