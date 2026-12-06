package com.pulsehr.tenant.feature;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.pulsehr.common.exception.BusinessRuleViolationException;
import com.pulsehr.common.exception.ErrorCode;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * Validates tenant-defined custom attributes (stored in PostgreSQL JSONB) against the tenant's
 * declared attribute schema ({@code {"badgeNumber":"STRING","remoteEligible":"BOOLEAN"}}).
 * Enables per-company custom fields with zero database schema migrations.
 */
@Component
public class CustomAttributeValidator {

    private static final TypeReference<Map<String, String>> SCHEMA_TYPE = new TypeReference<>() {};
    private static final TypeReference<Map<String, Object>> ATTR_TYPE = new TypeReference<>() {};

    private final ObjectMapper objectMapper;

    public CustomAttributeValidator(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    public void validate(String schemaJson, String attributesJson) {
        if (schemaJson == null || schemaJson.isBlank() || attributesJson == null || attributesJson.isBlank()) {
            return;
        }
        try {
            Map<String, String> schema = objectMapper.readValue(schemaJson, SCHEMA_TYPE);
            Map<String, Object> attributes = objectMapper.readValue(attributesJson, ATTR_TYPE);

            for (Map.Entry<String, Object> entry : attributes.entrySet()) {
                String expectedType = schema.get(entry.getKey());
                if (expectedType == null) {
                    throw new BusinessRuleViolationException(
                            ErrorCode.INVALID_CUSTOM_ATTRIBUTE,
                            "Unknown custom attribute '" + entry.getKey() + "' for this tenant"
                    );
                }
                if (!matchesType(entry.getValue(), expectedType)) {
                    throw new BusinessRuleViolationException(
                            ErrorCode.INVALID_CUSTOM_ATTRIBUTE,
                            "Custom attribute '" + entry.getKey() + "' must be of type " + expectedType
                    );
                }
            }
        } catch (BusinessRuleViolationException ex) {
            throw ex;
        } catch (Exception ex) {
            throw new BusinessRuleViolationException(
                    ErrorCode.INVALID_CUSTOM_ATTRIBUTE,
                    "Invalid custom attributes JSON payload: " + ex.getMessage()
            );
        }
    }

    private boolean matchesType(Object value, String expectedType) {
        if (value == null) {
            return true;
        }
        return switch (expectedType.toUpperCase()) {
            case "STRING" -> value instanceof String;
            case "NUMBER" -> value instanceof Number;
            case "BOOLEAN" -> value instanceof Boolean;
            default -> false;
        };
    }
}
