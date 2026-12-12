package com.taskforge.config;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;

/**
 * Enforces the single-JVM-per-PostgreSQL-database runtime contract.
 * The PostgreSQL session lock is released automatically if the process exits.
 */
@Component("databaseInstanceGuard")
public class DatabaseInstanceGuard {
    private static final Logger log = LoggerFactory.getLogger(DatabaseInstanceGuard.class);
    private static final long POSTGRES_LOCK_KEY = 0x5441534B464F5247L;

    private final DataSource dataSource;
    private Connection lockConnection;

    public DatabaseInstanceGuard(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @PostConstruct
    public void acquireExclusiveInstanceLock() {
        Connection candidate = null;
        try {
            candidate = dataSource.getConnection();
            String productName = candidate.getMetaData().getDatabaseProductName();
            if (!"PostgreSQL".equalsIgnoreCase(productName)) {
                log.info("Database instance guard relies on the embedded database's own process lock ({})", productName);
                return;
            }

            try (PreparedStatement statement = candidate.prepareStatement("SELECT pg_try_advisory_lock(?)")) {
                statement.setLong(1, POSTGRES_LOCK_KEY);
                try (ResultSet result = statement.executeQuery()) {
                    if (!result.next() || !result.getBoolean(1)) {
                        throw new IllegalStateException(
                                "Another TaskForge backend already owns this PostgreSQL database. "
                                        + "Run one backend JVM per database.");
                    }
                }
            }

            lockConnection = candidate;
            candidate = null;
            log.info("Acquired exclusive TaskForge PostgreSQL instance lock");
        } catch (SQLException ex) {
            throw new IllegalStateException("Unable to acquire the TaskForge PostgreSQL instance lock", ex);
        } finally {
            closeQuietly(candidate);
        }
    }

    @PreDestroy
    public void releaseExclusiveInstanceLock() {
        Connection connection = lockConnection;
        lockConnection = null;
        if (connection == null) return;

        try (PreparedStatement statement = connection.prepareStatement("SELECT pg_advisory_unlock(?)")) {
            statement.setLong(1, POSTGRES_LOCK_KEY);
            statement.execute();
            log.info("Released exclusive TaskForge PostgreSQL instance lock");
        } catch (SQLException ex) {
            log.warn("Unable to explicitly release PostgreSQL instance lock; closing its session", ex);
        } finally {
            closeQuietly(connection);
        }
    }

    private static void closeQuietly(Connection connection) {
        if (connection == null) return;
        try {
            connection.close();
        } catch (SQLException ex) {
            log.debug("Failed to close database instance lock connection", ex);
        }
    }
}
