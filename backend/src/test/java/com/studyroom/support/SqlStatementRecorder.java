package com.studyroom.support;

import java.util.ArrayList;
import java.util.List;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.resource.jdbc.spi.StatementInspector;
import org.springframework.boot.hibernate.autoconfigure.HibernatePropertiesCustomizer;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;

/**
 * Records the SQL that Hibernate sends on the current thread, so a test can check how many
 * statements an operation runs and what they say: whether filtering and paging happen in the
 * database, and that nothing runs once per row (N+1).
 *
 * <p>Register it with {@code @Import(SqlStatementRecorder.Registration.class)}, then call
 * {@link #record}. Only the calling thread's statements are recorded, so requests served on other
 * threads meanwhile don't interfere. Statements are recorded as Hibernate renders them, with
 * {@code ?} placeholders and without values. SQL sent through JDBC directly, such as
 * {@code JdbcTemplate}'s, bypasses Hibernate and isn't recorded.
 */
public final class SqlStatementRecorder implements StatementInspector {

    private static final ThreadLocal<List<String>> RECORDING = new ThreadLocal<>();

    /** Runs the action and returns the SQL statements it sent, in order. */
    public static List<String> record(Runnable action) {
        List<String> statements = new ArrayList<>();
        RECORDING.set(statements);
        try {
            action.run();
        } finally {
            RECORDING.remove();
        }
        return List.copyOf(statements);
    }

    @Override
    public String inspect(String sql) {
        List<String> statements = RECORDING.get();
        if (statements != null) {
            statements.add(sql);
        }
        return sql;
    }

    /** Installs the recorder as Hibernate's statement inspector. */
    @TestConfiguration(proxyBeanMethods = false)
    public static class Registration {

        @Bean
        HibernatePropertiesCustomizer sqlStatementRecorder() {
            return properties -> properties.put(AvailableSettings.STATEMENT_INSPECTOR, new SqlStatementRecorder());
        }
    }
}
