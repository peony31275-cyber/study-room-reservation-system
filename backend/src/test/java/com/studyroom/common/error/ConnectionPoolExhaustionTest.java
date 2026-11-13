package com.studyroom.common.error;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import javax.sql.DataSource;
import org.hibernate.exception.JDBCConnectionException;
import org.junit.jupiter.api.Test;
import org.postgresql.util.PSQLException;
import org.postgresql.util.ServerErrorMessage;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.jdbc.CannotGetJdbcConnectionException;
import org.springframework.security.authentication.InternalAuthenticationServiceException;
import org.springframework.transaction.CannotCreateTransactionException;

/**
 * Tells an exhausted connection pool from a database that can't be reached, with the exceptions a
 * real HikariCP pool throws, not hand-made look-alikes: a pool of one connection that's already
 * borrowed, and a pool whose database refuses every connection. Both time out with the same
 * exception type; only what it carries differs. Each is then wrapped the ways the application wraps
 * it.
 */
class ConnectionPoolExhaustionTest {

    @Test
    void theTimeoutOfAPoolWhoseConnectionsAreAllInUseIsExhaustionHoweverItIsWrapped() throws Exception {
        SQLTransientConnectionException timeout = exhaustedPoolTimeout();

        assertThat(timeout.getCause()).as("nothing failed: the connection was just busy").isNull();
        assertThat((Object) timeout.getNextException()).as("no next exception either").isNull();
        assertThat(ConnectionPoolExhaustion.causedBy(timeout)).isTrue();
        // A transaction that couldn't begin, a JDBC call, an access token whose account couldn't be read.
        assertThat(ConnectionPoolExhaustion.causedBy(new CannotCreateTransactionException(
                "Could not open JPA EntityManager for transaction",
                new JDBCConnectionException("Unable to acquire JDBC Connection", timeout)))).isTrue();
        assertThat(ConnectionPoolExhaustion.causedBy(new CannotGetJdbcConnectionException(
                "Failed to obtain JDBC Connection", timeout))).isTrue();
        assertThat(ConnectionPoolExhaustion.causedBy(new InternalAuthenticationServiceException(
                "Couldn't load the account of an access token",
                new CannotCreateTransactionException("Could not open JPA EntityManager for transaction", timeout))))
                .isTrue();
    }

    @Test
    void theTimeoutOfAPoolThatCantReachItsDatabaseIsNotExhaustion() throws Exception {
        SQLTransientConnectionException timeout = unreachableDatabaseTimeout();

        assertThat(timeout.getCause()).as("the refused connection").isInstanceOf(PSQLException.class);
        assertThat(timeout.getSQLState()).isEqualTo("08001");
        assertThat(ConnectionPoolExhaustion.causedBy(timeout)).isFalse();
        assertThat(ConnectionPoolExhaustion.causedBy(new CannotCreateTransactionException(
                "Could not open JPA EntityManager for transaction",
                new JDBCConnectionException("Unable to acquire JDBC Connection", timeout)))).isFalse();
    }

    @Test
    void otherFailuresAreNotExhaustion() {
        PSQLException deadlock = new PSQLException(new ServerErrorMessage("SERROR\0C40P01\0Mdeadlock detected\0"));

        assertThat(ConnectionPoolExhaustion.causedBy(new CannotAcquireLockException("deadlock", deadlock))).isFalse();
        assertThat(ConnectionPoolExhaustion.causedBy(new IllegalStateException("anything"))).isFalse();
        assertThat(ConnectionPoolExhaustion.causedBy(null)).isFalse();
    }

    @Test
    void aCauseChainThatLoopsEnds() {
        IllegalStateException first = new IllegalStateException("first");
        IllegalStateException second = new IllegalStateException("second", first);
        first.initCause(second);

        assertThat(ConnectionPoolExhaustion.causedBy(first)).isFalse();
    }

    // ---- Real pools ----

    /** A pool of one, over a data source whose connections are always healthy, asked for a second connection. */
    private static SQLTransientConnectionException exhaustedPoolTimeout() throws SQLException {
        HikariConfig config = new HikariConfig();
        config.setPoolName("exhausted-test-pool");
        config.setDataSource(healthyDataSource());
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(250);
        try (HikariDataSource pool = new HikariDataSource(config); Connection borrowed = pool.getConnection()) {
            assertThat(borrowed).isNotNull();
            return catchThrowableOfType(SQLTransientConnectionException.class, pool::getConnection);
        }
    }

    /** A pool whose database refuses every connection: nothing listens on its port. */
    private static SQLTransientConnectionException unreachableDatabaseTimeout() throws IOException {
        int closedPort;
        try (ServerSocket socket = new ServerSocket(0)) {
            closedPort = socket.getLocalPort();
        }
        HikariConfig config = new HikariConfig();
        config.setPoolName("unreachable-test-pool");
        config.setJdbcUrl("jdbc:postgresql://127.0.0.1:" + closedPort + "/nowhere");
        config.setUsername("nobody");
        config.setPassword("irrelevant");
        config.setConnectionTimeout(1000);
        config.setInitializationFailTimeout(-1);
        try (HikariDataSource pool = new HikariDataSource(config)) {
            return catchThrowableOfType(SQLTransientConnectionException.class, pool::getConnection);
        }
    }

    private static DataSource healthyDataSource() {
        return (DataSource) Proxy.newProxyInstance(ConnectionPoolExhaustionTest.class.getClassLoader(),
                new Class<?>[] {DataSource.class},
                (proxy, method, arguments) -> method.getName().equals("getConnection") ? healthyConnection() : neutral(method));
    }

    private static Connection healthyConnection() {
        return (Connection) Proxy.newProxyInstance(ConnectionPoolExhaustionTest.class.getClassLoader(),
                new Class<?>[] {Connection.class},
                (proxy, method, arguments) -> switch (method.getName()) {
                    case "isValid", "getAutoCommit" -> true;
                    case "getTransactionIsolation" -> Connection.TRANSACTION_READ_COMMITTED;
                    default -> neutral(method);
                });
    }

    /** What a method without behavior returns: false, zero or nothing. */
    private static Object neutral(Method method) {
        Class<?> type = method.getReturnType();
        if (type == boolean.class) {
            return false;
        }
        if (type == int.class) {
            return 0;
        }
        if (type == long.class) {
            return 0L;
        }
        return null;
    }
}
