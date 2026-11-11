/**
 * Login and student registration, the API's two public operations.
 *
 * <ul>
 *   <li>{@code POST /api/v1/auth/login} exchanges an email and password for a signed JWT access
 *       token (issued by {@link com.studyroom.security.TokenService}).</li>
 *   <li>{@code POST /api/v1/auth/register} creates an enabled {@code STUDENT} account. It doesn't
 *       log the user in.</li>
 *   <li>{@link com.studyroom.auth.PasswordPolicy} holds the password rules both apply.</li>
 * </ul>
 *
 * <p>Status: login implemented in Phase 1, Step 6; registration in Step 7.
 */
package com.studyroom.auth;
