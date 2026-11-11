/**
 * Student and administrator accounts: the {@link com.studyroom.user.User} entity (table
 * {@code app_user}), its package-private repository, and {@link com.studyroom.user.UserService},
 * which other modules use instead. {@code GET /api/v1/users/me} returns the caller's account.
 *
 * <p>Status: persistence implemented in Phase 1, Step 3; the service and {@code /users/me} in
 * Step 6. Registration follows in Step 7 (see {@code docs/architecture.md}).
 */
package com.studyroom.user;
