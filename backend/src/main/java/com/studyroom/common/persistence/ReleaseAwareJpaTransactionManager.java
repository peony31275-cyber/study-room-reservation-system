package com.studyroom.common.persistence;

import org.springframework.orm.jpa.JpaTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;

/**
 * Spring's {@link JpaTransactionManager}, which also runs the work {@link AfterConnectionRelease}
 * collected during a commit, once the transaction is over and its connection back in the pool.
 *
 * <p>Spring commits in this order: {@code doCommit}, the after-commit and after-completion callbacks,
 * then {@code doCleanupAfterCompletion}, which closes the transaction's {@code EntityManager} and so
 * returns its connection. The two overrides mark the start of a commit and its very end; the
 * transaction object Spring passes to both identifies the commit, so a transaction run from another's
 * callbacks keeps its work apart. Everything else is the superclass's.
 */
public class ReleaseAwareJpaTransactionManager extends JpaTransactionManager {

    @Override
    protected void doCommit(DefaultTransactionStatus status) {
        AfterConnectionRelease.committing(status.getTransaction());
        super.doCommit(status);
    }

    @Override
    protected void doCleanupAfterCompletion(Object transaction) {
        try {
            super.doCleanupAfterCompletion(transaction);
        } finally {
            AfterConnectionRelease.released(transaction);
        }
    }
}
