/**
 * Cross-cutting building blocks shared by all modules: {@code error} (RFC 9457 problem responses,
 * error codes, application exceptions, database error translation), {@code persistence} (the
 * auditing base class for entities, and the transaction manager that runs work once a committed
 * transaction's connection is back in the pool) and {@code web} (the page envelope and the problem
 * schema of the API documentation).
 *
 * <p>Status: persistence base class since Phase 1, Step 3; error handling since Step 5; web since
 * Step 9; work after the connection's release since Phase 3, Step 17 (see {@code docs/architecture.md}).
 */
package com.studyroom.common;
