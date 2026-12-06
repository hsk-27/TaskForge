package com.taskforge.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.EnvironmentAware;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.core.env.Environment;
import org.springframework.core.env.Profiles;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;

/**
 * Validates mandatory production security and credential invariants before
 * DataSource or web beans initialize when running under the {@code postgres} profile.
 */
@Component
public class ProductionConfigValidator implements BeanFactoryPostProcessor, EnvironmentAware, PriorityOrdered {

    private static final Logger log = LoggerFactory.getLogger(ProductionConfigValidator.class);

    private static final int MIN_PROD_PASSWORD_LENGTH = 8;

    private static final Set<String> DISALLOWED_WEAK_PASSWORDS = Set.of(
            "postgres",
            "password",
            "pass",
            "admin",
            "root",
            "secret",
            "changeme",
            "change_me",
            "change_me_strong_password",
            "replace_with_strong_password",
            "taskforge",
            "taskforge_pass",
            "123456",
            "12345678"
    );

    private Environment environment;

    @Override
    public void setEnvironment(Environment environment) {
        this.environment = environment;
    }

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory) throws BeansException {
        if (environment != null) {
            validate(environment);
        }
    }

    public void validate(Environment env) {
        if (env == null || !env.acceptsProfiles(Profiles.of("postgres"))) {
            return;
        }

        String username = readResolvedProperty(env, "spring.datasource.username",
                "Production configuration error: DB_USER (spring.datasource.username) must be explicitly configured when the 'postgres' profile is active.");
        if (isMissingOrUnresolved(username)) {
            throw new IllegalStateException(
                    "Production configuration error: DB_USER (spring.datasource.username) must be explicitly configured when the 'postgres' profile is active.");
        }

        if ("postgres".equalsIgnoreCase(username.trim())) {
            log.warn("Production datasource is configured with superuser role 'postgres'. Provision a dedicated least-privilege application role (e.g. 'taskforge_app').");
        }

        String password = readResolvedProperty(env, "spring.datasource.password",
                "Production configuration error: DB_PASSWORD (spring.datasource.password) must be explicitly set when the 'postgres' profile is active.");
        if (isMissingOrUnresolved(password)) {
            throw new IllegalStateException(
                    "Production configuration error: DB_PASSWORD (spring.datasource.password) must be explicitly set when the 'postgres' profile is active.");
        }

        String normalized = password.trim().toLowerCase(Locale.ROOT);
        if (DISALLOWED_WEAK_PASSWORDS.contains(normalized) || password.trim().length() < MIN_PROD_PASSWORD_LENGTH) {
            throw new IllegalStateException(
                    "Production configuration error: DB_PASSWORD does not meet minimum security requirements (must be non-default and at least "
                            + MIN_PROD_PASSWORD_LENGTH + " characters).");
        }

        String corsOrigins = env.getProperty("taskforge.cors.allowed-origins", "");
        for (String origin : corsOrigins.split(",")) {
            if ("*".equals(origin.trim())) {
                throw new IllegalStateException(
                        "Production configuration error: taskforge.cors.allowed-origins cannot contain an unrestricted wildcard '*'.");
            }
        }

        log.info("Production configuration validated cleanly (profile=postgres, dbUser={})", username.trim());
    }

    private static String readResolvedProperty(Environment env, String key, String missingMessage) {
        try {
            return env.getProperty(key);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException(missingMessage, ex);
        }
    }

    private static boolean isMissingOrUnresolved(String value) {
        if (value == null) return true;
        String trimmed = value.trim();
        return trimmed.isEmpty() || (trimmed.startsWith("${") && trimmed.endsWith("}"));
    }
}
