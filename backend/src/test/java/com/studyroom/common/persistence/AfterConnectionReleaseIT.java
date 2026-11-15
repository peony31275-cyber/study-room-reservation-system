package com.studyroom.common.persistence;

import static org.assertj.core.api.Assertions.assertThat;

import com.studyroom.support.BookingApiTest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * Work handed to {@link AfterConnectionRelease} during a commit runs once the transaction is over and
 * its connection back in the pool, before the commit returns to its caller; anywhere else it runs at
 * once. Against the application's own transaction manager and PostgreSQL. The callbacks here are
 * plain completion callbacks, the phase an {@code AFTER_COMMIT} {@code @TransactionalEventListener}
 * runs in; {@code AvailabilityCacheIT} shows the cache's invalidation waiting in the same way.
 */
@BookingApiTest
class AfterConnectionReleaseIT {

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired
    private DataSource dataSource;

    @Autowired
    private JdbcTemplate jdbc;

    private final List<String> events = new ArrayList<>();

    @Test
    void theApplicationCommitsWithTheReleaseAwareTransactionManager() {
        assertThat(transactionManager).isInstanceOf(ReleaseAwareJpaTransactionManager.class);
    }

    @Test
    void workHandedOverDuringACommitRunsOnceTheConnectionIsBackInThePoolBeforeTheCommitReturns() {
        AtomicReference<Connection> connection = new AtomicReference<>();
        transactions().executeWithoutResult(status -> {
            connection.set(DataSourceUtils.getConnection(dataSource));   // the transaction's own connection
            jdbc.queryForObject("SELECT 1", Integer.class);
            onCompletion(() -> {
                events.add("callback: " + state(connection.get()));
                AfterConnectionRelease.run(() -> events.add("work: " + state(connection.get())));
                events.add("callback done");
            });
        });
        events.add("returned");

        assertThat(events).containsExactly(
                "callback: resources bound, connection checked out",
                "callback done",
                "work: resources released, connection back in the pool",
                "returned");
    }

    @Test
    void workHandedOverOutsideATransactionRunsAtOnce() {
        AfterConnectionRelease.run(() -> events.add("work"));
        events.add("after the call");

        assertThat(events).containsExactly("work", "after the call");
    }

    @Test
    void workHandedOverWhileATransactionRollsBackRunsAtOnceInTheCallback() {
        transactions().executeWithoutResult(status -> {
            onCompletion(() -> {
                AfterConnectionRelease.run(() -> events.add("work"));
                events.add("callback done");
            });
            status.setRollbackOnly();
        });
        events.add("returned");

        assertThat(events).containsExactly("work", "callback done", "returned");
    }

    @Test
    void aTransactionRunFromAnotherCommitsCallbackKeepsItsWorkApartAndNothingIsLost() {
        TransactionTemplate inner = transactions();
        inner.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        transactions().executeWithoutResult(outer -> {
            jdbc.queryForObject("SELECT 1", Integer.class);
            onCompletion(() -> {
                AfterConnectionRelease.run(() -> events.add("outer work 1"));
                inner.executeWithoutResult(status -> {
                    jdbc.queryForObject("SELECT 1", Integer.class);
                    onCompletion(() -> AfterConnectionRelease.run(() -> events.add("inner work")));
                });
                events.add("inner returned");
                AfterConnectionRelease.run(() -> events.add("outer work 2"));
            });
        });
        events.add("outer returned");

        assertThat(events).containsExactly("inner work", "inner returned", "outer work 1", "outer work 2", "outer returned");
    }

    @Test
    void aFailingPieceOfWorkIsLoggedTheRestStillRunsAndTheCallerIsNotTold() {
        transactions().executeWithoutResult(status -> onCompletion(() -> {
            AfterConnectionRelease.run(() -> {
                throw new IllegalStateException("simulated failure of deferred work");
            });
            AfterConnectionRelease.run(() -> events.add("next work"));
        }));
        events.add("returned");

        assertThat(events).containsExactly("next work", "returned");
    }

    private TransactionTemplate transactions() {
        return new TransactionTemplate(transactionManager);
    }

    private static void onCompletion(Runnable callback) {
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                callback.run();
            }
        });
    }

    /** Whether the transaction's resources are still bound to this thread, and its connection still checked out. */
    private static String state(Connection connection) {
        String resources = TransactionSynchronizationManager.getResourceMap().isEmpty() ? "resources released" : "resources bound";
        try {
            // A pooled connection's handle reports closed once it's back in the pool.
            return resources + ", " + (connection.isClosed() ? "connection back in the pool" : "connection checked out");
        } catch (SQLException unexpected) {
            throw new IllegalStateException(unexpected);
        }
    }
}
