package com.taskforge.security;

import com.taskforge.config.ProductionConfigValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

import static org.junit.jupiter.api.Assertions.*;

class SecurityHardeningTest {

    private final ProductionConfigValidator validator = new ProductionConfigValidator();

    @Test
    @DisplayName("SecretRedactor masks credentials, tokens, keys, and URIs while preserving safe fields")
    void testSecretRedaction() {
        String rawUri = "Connection failed to jdbc:postgresql://taskforge_app:Sup3r@S3cr3t!@db.internal:5432/taskforge";
        String redactedUri = SecretRedactor.redactText(rawUri);
        assertFalse(redactedUri.contains("Sup3r@S3cr3t!"));
        assertTrue(redactedUri.contains("jdbc:postgresql://taskforge_app:[REDACTED]@db.internal:5432/taskforge"));

        String rawPayload = "{\"limit\":2500,\"dependsOnJobId\":\"abc-123\",\"apiKey\":\"sk-1234567890abcdef1234\",\"password\":\"TopSecretPass\",\"authorization\":\"Bearer eyJhbGciOiJIUzI1NiJ9.payload\"}";
        String redactedPayload = SecretRedactor.redactPayload(rawPayload);
        assertFalse(redactedPayload.contains("TopSecretPass"));
        assertFalse(redactedPayload.contains("sk-1234567890abcdef1234"));
        assertFalse(redactedPayload.contains("eyJhbGciOiJIUzI1NiJ9"));
        assertTrue(redactedPayload.contains("\"limit\":2500"));
        assertTrue(redactedPayload.contains("\"dependsOnJobId\":\"abc-123\""));
        assertTrue(redactedPayload.contains("\"password\":\"[REDACTED]\""));
        assertTrue(redactedPayload.contains("\"apiKey\":\"[REDACTED]\""));

        String syntheticToken = "ghp_" + "AbCdEfGhIjKlMnOpQrStUvWxYz012345";
        String rawKv = "DB_PASSWORD=PlaintextValue123 token=" + syntheticToken;
        String redactedKv = SecretRedactor.redactText(rawKv);
        assertFalse(redactedKv.contains("PlaintextValue123"));
        assertFalse(redactedKv.contains(syntheticToken));
    }

    @Test
    @DisplayName("ProductionConfigValidator allows non-postgres local profiles without Postgres credentials")
    void testLocalProfileSkipsProductionValidation() {
        MockEnvironment localEnv = new MockEnvironment();
        localEnv.setActiveProfiles("local");
        assertDoesNotThrow(() -> validator.validate(localEnv));
    }

    @Test
    @DisplayName("ProductionConfigValidator rejects missing, unresolved, or weak Postgres credentials without leaking secret")
    void testPostgresProfileRejectsInsecureCredentials() {
        MockEnvironment missingPassword = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app");
        missingPassword.setActiveProfiles("postgres");
        assertThrows(IllegalStateException.class, () -> validator.validate(missingPassword));

        MockEnvironment unresolved = new MockEnvironment()
                .withProperty("spring.datasource.username", "${DB_USER}")
                .withProperty("spring.datasource.password", "${DB_PASSWORD}");
        unresolved.setActiveProfiles("postgres");
        assertThrows(IllegalStateException.class, () -> validator.validate(unresolved));

        String weakSecret = "replace_with_strong_password";
        MockEnvironment placeholder = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app")
                .withProperty("spring.datasource.password", weakSecret);
        placeholder.setActiveProfiles("postgres");
        IllegalStateException ex = assertThrows(IllegalStateException.class, () -> validator.validate(placeholder));
        assertFalse(ex.getMessage().contains(weakSecret));

        MockEnvironment wildcardCors = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Key2026")
                .withProperty("taskforge.cors.allowed-origins", "*");
        wildcardCors.setActiveProfiles("postgres");
        assertThrows(IllegalStateException.class, () -> validator.validate(wildcardCors));
    }

    @Test
    @DisplayName("ProductionConfigValidator accepts strong non-default Postgres credentials and explicit CORS origins")
    void testPostgresProfileAcceptsValidConfig() {
        MockEnvironment valid = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Key2026")
                .withProperty("taskforge.cors.allowed-origins", "https://taskforge.internal");
        valid.setActiveProfiles("postgres");
        assertDoesNotThrow(() -> validator.validate(valid));
    }
}
