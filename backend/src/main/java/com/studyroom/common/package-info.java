/**
 * Cross-cutting building blocks shared by all modules: {@code error} (RFC 9457 problem responses,
 * error codes, application exceptions, database error translation) and {@code persistence} (the
 * auditing base class for entities).
 *
 * <p>Status: persistence base class since Phase 1, Step 3; error handling since Step 5 (see
 * {@code docs/architecture.md}).
 */
package com.studyroom.common;
