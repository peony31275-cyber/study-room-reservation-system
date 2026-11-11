/**
 * Seat availability queries.
 *
 * <p>PostgreSQL is the source of truth. The Redis cache-aside layer is only a read optimization:
 * it is never authoritative and is never consulted when deciding whether a booking is allowed.
 *
 * <p>Status: planned for Phase 2 (queries) and Phase 3 (caching); see {@code docs/architecture.md}.
 */
package com.studyroom.availability;
