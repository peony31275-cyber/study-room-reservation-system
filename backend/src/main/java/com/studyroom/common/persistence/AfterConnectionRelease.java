package com.studyroom.common.persistence;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Work for the moment a transaction is completely over: committed, and its database connection back in
 * the pool. It runs on the thread that committed, before the transactional call returns to its caller.
 *
 * <p>Spring runs a transaction's completion callbacks, an {@code AFTER_COMMIT}
 * {@code @TransactionalEventListener} among them, before it releases the transaction's connection. So
 * whatever they wait for (a Redis round trip, say) keeps a pooled connection checked out that has
 * nothing left to do, and a slow Redis would leave the pool short of connections. Work handed to
 * {@link #run} during a commit waits until {@link ReleaseAwareJpaTransactionManager} has released the
 * connection, then runs in the order it was handed over. It still runs before the caller gets control
 * back, so whatever the caller does next (answering an HTTP request, say) comes after it, exactly as
 * if it had run in the callback.
 *
 * <p>Outside a commit (no transaction, a rollback's callbacks, a transaction manager other than
 * {@link ReleaseAwareJpaTransactionManager}), the work runs at once, as it would have without this
 * class. Nothing is ever handed to another thread, and nothing is ever dropped.
 */
public final class AfterConnectionRelease {

    private static final Logger log = LoggerFactory.getLogger(AfterConnectionRelease.class);

    /**
     * The commits in progress on this thread, the innermost first: a commit's callbacks can run a
     * transaction of their own ({@code REQUIRES_NEW}), which commits and releases inside the outer one's.
     */
    private static final ThreadLocal<Deque<Commit>> COMMITS = new ThreadLocal<>();

    private AfterConnectionRelease() {
    }

    /**
     * Runs {@code work} once the transaction committing on this thread has released its connection, or at
     * once if none is committing.
     */
    public static void run(Runnable work) {
        Deque<Commit> commits = COMMITS.get();
        if (commits == null || commits.isEmpty()) {
            work.run();
            return;
        }
        commits.peek().work().add(work);
    }

    /** {@code transaction} starts to commit: work handed to {@link #run} from now on waits for its release. */
    static void committing(Object transaction) {
        Deque<Commit> commits = COMMITS.get();
        if (commits == null) {
            commits = new ArrayDeque<>();
            COMMITS.set(commits);
        }
        commits.push(new Commit(transaction, new ArrayList<>()));
    }

    /**
     * {@code transaction} is over and its connection released: runs the work handed over during its
     * commit. Nothing happens for a transaction that never started to commit (a rollback). A failure is
     * logged, the rest of the work still runs, and the caller isn't told: the transaction has committed,
     * as with an exception thrown by a completion callback.
     */
    static void released(Object transaction) {
        Deque<Commit> commits = COMMITS.get();
        if (commits == null || commits.isEmpty() || commits.peek().transaction() != transaction) {
            return;
        }
        Commit commit = commits.pop();
        if (commits.isEmpty()) {
            COMMITS.remove();
        }
        for (Runnable work : commit.work()) {
            try {
                work.run();
            } catch (RuntimeException failure) {
                log.error("Work that waited for a committed transaction's connection to be released failed", failure);
            }
        }
    }

    private record Commit(Object transaction, List<Runnable> work) {
    }
}
