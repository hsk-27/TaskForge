package com.taskforge.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.taskforge.config.CorsProperties;
import com.taskforge.config.ProductionConfigValidator;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.env.YamlPropertySourceLoader;
import org.springframework.core.env.PropertySource;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.mock.env.MockEnvironment;

import java.nio.charset.StandardCharsets;
import java.util.List;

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

        // H8 regression: additional KV keys, unquoted numeric JSON values, and token/header fields
        String extendedKv = "token=plainSecret99 pwd=MyPwdValue authorization: Bearer jwtTokenValue connection_string=Server=db;Password=123 database_url=postgres://u:p@host/db";
        String redactedExtendedKv = SecretRedactor.redactText(extendedKv);
        assertFalse(redactedExtendedKv.contains("plainSecret99"));
        assertFalse(redactedExtendedKv.contains("MyPwdValue"));
        assertFalse(redactedExtendedKv.contains("jwtTokenValue"));
        assertFalse(redactedExtendedKv.contains("Server=db"));
        assertFalse(redactedExtendedKv.contains("postgres://u:p@host/db"));

        String extendedJson = "{\"password\":123456,\"x-api-key\":\"key-999\",\"accessToken\":\"acc-111\",\"refreshToken\":\"ref-222\",\"limit\":500}";
        String redactedExtendedJson = SecretRedactor.redactPayload(extendedJson);
        assertFalse(redactedExtendedJson.contains("123456"));
        assertFalse(redactedExtendedJson.contains("key-999"));
        assertFalse(redactedExtendedJson.contains("acc-111"));
        assertFalse(redactedExtendedJson.contains("ref-222"));
        assertTrue(redactedExtendedJson.contains("\"password\":\"[REDACTED]\""));
        assertTrue(redactedExtendedJson.contains("\"limit\":500"));

        String quotedAndSchemeKv = "token=\"quotedSecret99\" pwd='singleQuotedPwd' connection_string=\"Server=db;Password=123\" database_url=\"postgres://u:p@host/db\" Authorization: Token opaqueTok456 Authorization: ApiKey apiKey789";
        String redactedQuoted = SecretRedactor.redactText(quotedAndSchemeKv);
        assertFalse(redactedQuoted.contains("quotedSecret99"));
        assertFalse(redactedQuoted.contains("singleQuotedPwd"));
        assertFalse(redactedQuoted.contains("Server=db"));
        assertFalse(redactedQuoted.contains("postgres://u:p@host/db"));
        assertFalse(redactedQuoted.contains("opaqueTok456"));
        assertFalse(redactedQuoted.contains("apiKey789"));
    }

    @Test
    @DisplayName("SecretRedactor preserves valid JSON when redacting JSON-escaped quoted KV secrets and nested escaped payloads")
    void testJsonEscapedSecretRedaction() throws Exception {
        ObjectMapper mapper = new ObjectMapper();

        // Exact E2E repro payload: JSON-escaped quoted KV + unquoted numeric secret + Authorization scheme KV
        String reproPayload = "{\"password\":123456,\"note\":\"token=\\\"quotedSecret99\\\" Authorization: ApiKey apiKey789\",\"durationMs\":30}";
        String redactedRepro = SecretRedactor.redactPayload(reproPayload);
        assertFalse(redactedRepro.contains("123456"));
        assertFalse(redactedRepro.contains("quotedSecret99"));
        assertFalse(redactedRepro.contains("apiKey789"));
        assertTrue(redactedRepro.contains("token=\\\"[REDACTED]\\\""));
        assertTrue(redactedRepro.contains("Authorization: ApiKey [REDACTED]"));
        JsonNode reproNode = mapper.readTree(redactedRepro);
        assertEquals("[REDACTED]", reproNode.get("password").asText());
        assertEquals("token=\"[REDACTED]\" Authorization: ApiKey [REDACTED]", reproNode.get("note").asText());
        assertEquals(30, reproNode.get("durationMs").asInt());
        assertEquals(redactedRepro, SecretRedactor.redactPayload(redactedRepro));

        // Escaped single-quoted KV (raw and JSON-escaped) and escaped quotes inside \"...\"
        String rawEscapedSq = "pwd=\\'singleQuotedPwd\\' token=\\'two words secret\\'";
        String redactedRawSq = SecretRedactor.redactText(rawEscapedSq);
        assertFalse(redactedRawSq.contains("singleQuotedPwd"));
        assertFalse(redactedRawSq.contains("two words secret"));
        assertEquals("pwd=\\'[REDACTED]\\' token=\\'[REDACTED]\\'", redactedRawSq);

        String innerEscaped = "{\"note\":\"token=\\\"a\\\\\\\"b\\\" pwd=\\\"c\\\\\\\\\\\" Authorization: ApiKey \\\"apiKey789\\\" Bearer \\\"jwt2\\\"\",\"other\":\"safe\"}";
        String redactedInner = SecretRedactor.redactPayload(innerEscaped);
        assertFalse(redactedInner.contains("a\\\\\\\"b"));
        assertFalse(redactedInner.contains("apiKey789"));
        assertFalse(redactedInner.contains("jwt2"));
        JsonNode innerNode = mapper.readTree(redactedInner);
        assertEquals("safe", innerNode.get("other").asText());
        assertEquals("token=\"[REDACTED]\" pwd=\"[REDACTED]\" Authorization: ApiKey \"[REDACTED]\" Bearer \"[REDACTED]\"",
                innerNode.get("note").asText());

        // Backslash parity boundary: \\" closes outer JSON string and must never cross into "other"
        String boundaryPayload = "{\"note\":\"token=\\\"a\\\\\",\"other\":\"safe\"}";
        String redactedBoundary = SecretRedactor.redactPayload(boundaryPayload);
        assertFalse(redactedBoundary.contains("a\\\\"));
        JsonNode boundaryNode = mapper.readTree(redactedBoundary);
        assertEquals("safe", boundaryNode.get("other").asText());

        // Nested JSON-escaped secret fields (quoted and unquoted numeric)
        String nestedJsonPayload = "{\"note\":\"{\\\"password\\\":\\\"innerSecret\\\",\\\"dbPass\\\":987654,\\\"limit\\\":500}\"}";
        String redactedNested = SecretRedactor.redactPayload(nestedJsonPayload);
        assertFalse(redactedNested.contains("innerSecret"));
        assertFalse(redactedNested.contains("987654"));
        JsonNode outerNode = mapper.readTree(redactedNested);
        JsonNode nestedNode = mapper.readTree(outerNode.get("note").asText());
        assertEquals("[REDACTED]", nestedNode.get("password").asText());
        assertEquals("[REDACTED]", nestedNode.get("dbPass").asText());
        assertEquals(500, nestedNode.get("limit").asInt());

        // Unquoted secrets before \" or \\ and unclosed \" inside JSON strings must keep valid JSON
        String trailingEscapePayload = "{\"note\":\"token=secret123\\\" Authorization: ApiKey apiKey789\\\" tail\",\"unclosed\":\"token=\\\"leak\",\"other\":\"ok\"}";
        String redactedTrailing = SecretRedactor.redactPayload(trailingEscapePayload);
        assertFalse(redactedTrailing.contains("secret123"));
        assertFalse(redactedTrailing.contains("apiKey789"));
        assertFalse(redactedTrailing.contains("leak"));
        JsonNode trailingNode = mapper.readTree(redactedTrailing);
        assertEquals("ok", trailingNode.get("other").asText());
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

        MockEnvironment schemeWildcardCors = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Key2026")
                .withProperty("taskforge.cors.allowed-origins[0]", "https://*");
        schemeWildcardCors.setActiveProfiles("postgres");
        assertThrows(IllegalStateException.class, () -> validator.validate(schemeWildcardCors));

        MockEnvironment httpWildcardCors = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Key2026")
                .withProperty("taskforge.cors.allowed-origins", "http://localhost:3000,http://*");
        httpWildcardCors.setActiveProfiles("postgres");
        assertThrows(IllegalStateException.class, () -> validator.validate(httpWildcardCors));

        MockEnvironment userinfoWildcardCors = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Key2026")
                .withProperty("taskforge.cors.allowed-origins", "https://user@*");
        userinfoWildcardCors.setActiveProfiles("postgres");
        assertThrows(IllegalStateException.class, () -> validator.validate(userinfoWildcardCors));

        MockEnvironment multiWildcardCors = new MockEnvironment()
                .withProperty("spring.datasource.username", "taskforge_app")
                .withProperty("spring.datasource.password", "Str0ng!Prod#Key2026")
                .withProperty("taskforge.cors.allowed-origins", "https://*.*:8443");
        multiWildcardCors.setActiveProfiles("postgres");
        assertThrows(IllegalStateException.class, () -> validator.validate(multiWildcardCors));
    }

    @Test
    @DisplayName("CorsProperties and ProductionConfigValidator bind YAML list CORS configurations")
    void testYamlListCorsBindingAndValidation() throws Exception {
        String yaml = """
                spring:
                  datasource:
                    username: taskforge_app
                    password: Str0ng!Prod#Key2026
                taskforge:
                  cors:
                    allowed-origins:
                      - https://console.internal
                      - https://*
                """;
        YamlPropertySourceLoader loader = new YamlPropertySourceLoader();
        List<PropertySource<?>> sources = loader.load("testYaml",
                new ByteArrayResource(yaml.getBytes(StandardCharsets.UTF_8)));

        MockEnvironment env = new MockEnvironment();
        env.setActiveProfiles("postgres");
        for (PropertySource<?> src : sources) {
            env.getPropertySources().addLast(src);
        }

        CorsProperties bound = Binder.get(env).bind("taskforge.cors", CorsProperties.class).get();
        assertEquals(List.of("https://console.internal", "https://*"), bound.getAllowedOrigins());
        assertThrows(IllegalStateException.class, () -> validator.validate(env));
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
